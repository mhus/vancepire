# Schema-Migration & Deployment-Choreografie (MongoDB)

Status: **Framework implementiert** (2026-08-11, §10) — Runner + Marker + Lock +
Ordering stehen, noch **keine** Migration darauf umgezogen. Das Design von
2026-08-02 darunter gilt weiter, mit den in §10.1–10.3 dokumentierten
Abweichungen (Versions-Modell, Ordering, Migratoren als Klassen statt Beans).

> Wie Datenbank-Migrationen bei MongoDB sauber laufen, wenn irgendwann Multi-Pod
> und Rolling-Deploys dazukommen. MongoDB hat kein zentrales Schema, das man
> „umschaltet" — gemischte Dokument-Shapes sind der Normalfall, nicht die
> Ausnahme. Deshalb ist das hier **kein** Flyway/Liquibase-Port, sondern eine
> Aufteilung in zwei Zuständigkeiten mit einer klaren Grenze.

## 1. Das Problem (warum SQL-Denke hier bricht)

Bei SQL war das Modell: eine Version, DDL blockierend, Migrator läuft **vor**
App-Start, danach passt das Schema. Funktioniert, weil die alte App-Version vor
dem Schema-Wechsel gestoppt ist.

MongoDB kennt kein Schema zum Umschalten. Eine Collection enthält gemischte
Shapes, bis alle Dokumente umgeschrieben sind. Der Zustand „alte + neue
Code-Version laufen gleichzeitig gegen dieselbe DB" ist beim k8s-Rolling-Deploy
**garantiert** (asynchroner Durchstart) und bei Mongo generell dauerhaft möglich.

### Der Lost-Update, der naive Migration kaputt macht

Ein „migriere beim Boot des neuen Pods"-Ansatz (so macht es u.a. Mongock) ist im
schlimmstmöglichen Moment aktiv — alte Pods leben noch:

```
Doc: {old: 5}
Backfill läuft:        {old: 5, new: 5}
Pod A (alte Version, noch nicht gestoppt) schreibt Business-Update:
                       {old: 7, new: 5}   ← A kennt 'new' nicht
Neuer Pod liest Autorität = new = 5   → A's 7 unsichtbar → verloren
```

Ursache in einem Satz: **Solange ein alter Pod lebt, ist er ein autoritativer
Schreiber des alten Shapes — und man kann ihn nicht dazu bringen, das neue Feld
mitzuschreiben, weil sein Code es nicht kennt.** Die Migration darf deshalb
niemals der Moment sein, an dem die Lese-Autorität aufs neue Feld kippt.

Konsequenz: **keine fertige Bibliothek löst das.** Mongock/Liquibase geben
Versions-Tracking + einen Distributed-Lock — aber der Lock verhindert nur *zwei
gleichzeitige Migrationen* (neu-gegen-neu), **nicht** den *gleichzeitig
schreibenden Alt-Pod* (alt-gegen-neu). Das ist Deployment-Choreografie, nicht
Tooling. (Zusatzrisiko konkret: Mongock v5 hängt eng an Spring-Data-`MongoTemplate`;
Spring-Boot-4-Kompatibilität ungeklärt — für unseren Stack ohnehin riskant.)

## 2. Die Aufteilung (fix)

Zwei Zuständigkeiten, eine Grenze. Der einzige geteilte Berührungspunkt ist ein
im Code deklariertes Signal (`requiredDataVersion`, §5).

| Stück | Wo | Verantwortung |
|---|---|---|
| **Migrator** (always-on, gate-in-one) | `vance-shared`, im brain-Boot | DB auf geforderte Version bringen; idempotent; neu-gegen-neu via Lease |
| **Deploy-Choreografie** | **extern** (`wb` / k8s / Operator) | alt-gegen-neu quiescen — **nur** bei breaking Changes |

**Kernprinzip:** Boot-Migration ist *nur* wegen des konkurrierenden Alt-Schreibers
gefährlich. Wenn das Quiescing der Alt-Schreiber **außerhalb** von brain liegt,
ist der Boot-Migrator in allen Fällen sicher — und im Single-Instance-Fall
(ein Docker) trivial korrekt, weil es dort keinen Alt-Schreiber gibt. brain
koordiniert seinen eigenen Rollout **nicht**; es migriert immer und vertraut
darauf, dass die Vorbedingung draußen hergestellt wurde.

## 3. Migrator — always-on, im App-Boot

- **Läuft bei jedem Boot.** Blockiert die Readiness, bis die DB auf der
  geforderten Version ist. Ist alles angewandt → Millisekunden-No-op, weiter.
  Schlägt eine Migration fehl → brain kommt **nicht** hoch (fail-fast).
- **Der Migrator ist gleichzeitig das Kompat-Gate.** Kann er die DB nicht auf die
  geforderte Version bringen (z.B. weil ein zu alter Code auf eine zu neue DB
  trifft, Rollback-Fall), verweigert brain den Start — statt Daten zu zerlegen.
  Ein separates Read-only-Gate ist damit überflüssig.
- **Single-Docker / Single-Pod:** läuft einfach, jeder Boot, keine externe
  Koordination nötig. Das ist der häufige Fall auf aktuellem Projektstand.
- **Nebenläufigkeit neu-gegen-neu:** beim normalen Scale-up booten N neue Pods
  gleichzeitig — nur einer darf migrieren, der Rest wartet/überspringt. Deckt der
  **Marker-Insert mit `DuplicateKeyException`-Catch** (Marker-Doc in einer
  dedizierten Collection) bzw. der vorhandene **`ClusterMasterStore`-Lease** ab.
- **Merksatz:** Das externe Deployment regelt **alt gegen neu**, der Lease/Marker
  regelt **neu gegen neu**. Beides nötig, beides billig, beides existiert schon.
- **Ort:** Runner + Registry + Marker in `vance-shared`, damit brain (Auto beim
  Boot) **und** anus (manueller Trigger, z.B. Ops/CLI) denselben Stand sehen.
  Primärmodus ist Auto im brain-Boot. Ein `migrate-on-boot`-Flag erlaubt das
  Abschalten des Auto-Laufs für den seltenen Multi-Pod-Rolling-Fall, in dem die
  externe Choreografie den Lauf explizit steuern will.

### Marker-Schema (`schema_migrations`)

Named Migrations (Rails/Mongock-Stil), **kein** monolithischer Integer-Counter —
passt besser zu einem Doc-Store, wo Änderungen oft eine einzelne Collection
betreffen. Ein Dokument pro benannter Migration:

```
collection: schema_migrations
{
  _id:            "2026-08-01_001",                // ISO-Datum + Counter, stabile ID
  status:         "APPLIED" | "BASELINED" | "FAILED",  // typisiertes Enum, nicht lowercase
  migrationClass: "de.mhus…Migrator_2026_08_01_…", // wer es war
  appliedAt:      ISODate,
  appliedByPod:   "<host>/<uuid8>",
  durationMs:     1234,
  error:          "IllegalStateException: …"       // nur bei FAILED
}
```

- Die *Version* der DB wird aus diesen Zeilen abgeleitet (höchste `APPLIED`/`BASELINED`-ID),
  Pending = alles darüber — Details und Sonderfälle in §10.1.
- Migrationen sind **plain classes** mit `up(context)`, die ID trägt die
  Registry-Zeile (§10). Idempotent per Definition (selbst-leernde Filter wo
  möglich).

### Bestehende Backfills einordnen

Heute existieren drei hand-geschriebene One-Shot-Backfills, die noch **auf jedem
Pod** per `@PostConstruct` laufen und sich auf Idempotenz verlassen (alle
**ohne** Marker-Doc — der einzige marker-gegatete Backfill,
`PermissionGrantMigration` teamIds→Grants, ist inzwischen entfernt):

- `TrashPathMigration` — nur Regex-Filter `^_bin/` (harter Cutover, für Multi-Pod
  **nicht** tragfähig — dient hier als Negativbeispiel).
- `DocumentVersionBackfillMigration` — Filter `version exists:false`.
- `ToolHealthVersionBackfillMigration`.

Diese ziehen später auf das `schema_migrations`-Framework um (eigener Track).

## 4. Deploy-Choreografie — extern, bedingt

Die Intelligenz ist ein **Branch im Deploy-Tooling** (`wb mini deploy` /
`wb release`), getrieben vom deklarierten Signal — kein Zauber, keine Logik in
brain.

- **Non-breaking (additiv):** stumpfes Rolling-Update. Der Migrator läuft additiv
  auf den neuen Pods, kein Schreiber-Konflikt. Fertig. Das ist der
  unproblematische Default und deckt die große Mehrheit der Releases.
- **Breaking:** der externe Koordinator quiesced die Alt-Schreiber **vorher**,
  *dann* neue Pods hoch → der erste neue Pod migriert gegen ruhende DB, der Rest
  überspringt via Marker.

```
1. DB-Migrationsstand lesen  (schema_migrations)
2. vs. requiredDataVersion des neuen Images vergleichen
3a. kompatibel (additiv)  → kubectl rollout, Rolling-Update, fertig
3b. breaking              → Choreografie:
      quiesce (replicas=0 ODER Maintenance-Flag + Drain)
      → Migration-Job (neues Image, oder erster neuer Pod)
      → neue Pods hoch
      → freigeben
```

### Quiesce-Varianten

| | `replicas=0` | App-Maintenance-Mode |
|---|---|---|
| Code | null | Flag + Drain + Ack-Barriere |
| UX | Connection-Error | 503-Maintenance-Page |
| Migration läuft | separater k8s-Job (neues Image) | im lebenden Pod (Master-Lease) |
| Alt-Schreiber-Sicherheit | definitorisch (keine App) | nur mit den 3 Bedingungen |

Für aktuellen Stand (ein Pod, v0.1.0) ist **`replicas=0` + Migration-Job** der
ehrlich billigste sichere Weg — null Code.

**Maintenance-Mode** (geplant, erst wenn Multi-Pod mit „darf nicht hart
ausfallen" real wird) ist nur dann *genauso sicher* wie `replicas=0`, wenn drei
Bedingungen strikt gelten:

1. **Disable-Flag global bestätigt propagiert**, bevor die Migration Daten
   anfasst — Ack-Barriere (jeder lebende Pod quittiert „quiesced"), nicht
   fire-and-forget. Fan-out via Settings-Cascade / `DocumentChangedEvent` /
   Redis-Pub-Sub; das *Acknowledgement zurück* ist der oft vergessene Teil.
2. **In-flight-Requests drainen** nach dem Flip, bevor migriert wird.
3. **Gate-Code muss ein Release vorher da sein** — ein alter Pod honoriert den
   Flag nur, wenn sein Code ihn kennt.

## 5. Das verbindende Signal: `requiredDataVersion`

Eine einzige Source-of-Truth im Code (Version oder Menge der geforderten
Migration-IDs). Daraus fällt alles:

- **Migrator** weiß, *was* zu tun ist, und bringt die DB dorthin.
- **Deployment** weiß, *ob* choreografiert werden muss: verlangt das neue Image
  eine höhere Version als die DB → breaking → §4 3b. Sonst → Rolling.
- **Fail-fast:** kommt brain gegen eine DB hoch, deren Stand der Code nicht
  unterstützt → Boot-Fail statt Korruption.

## 6. Die Kompatibilitäts-Leiter (verbindliche Konvention)

Jede Schema-Änderung fällt in genau eine Stufe:

- **additiv** (neues Feld, neue Collection) → **frei**, keine Zeremonie, nur
  tolerantes Lesen (Jackson: `@JsonAlias`, Defaults, `FAIL_ON_UNKNOWN_PROPERTIES=false`).
- **breaking, Downtime ok** → **`replicas=0` / Maintenance-Mode**, kein
  Live-Backfill. Migration läuft gegen ruhende DB → Lost-Update definitorisch aus.
- **breaking, Zero-Downtime Pflicht** → **3-Release Dual-Write-Tanz** (§7).
  **Erst bauen, wenn ein Endpunkt wirklich nicht abschaltbar ist.** Bis dahin
  nicht.

**Tolerantes Lesen ist die eigentliche Versicherung, nicht der Migrator.**

## 7. Der 3-Release-Dual-Write-Tanz (nur echtes Zero-Downtime)

Für den seltenen Fall, dass eine breaking Änderung ohne jede Downtime laufen
muss. Das alte Feld bleibt über das **gesamte** Mischfenster die Autorität; die
Migration ist Aufholen, nie das Umschalten:

1. **Release N — dual-write, alt bleibt autoritativ.** Neuer Code liest weiter
   `old`, schreibt `old` **und** `new`. Alte Pods schreiben nur `old`. → `old`
   immer aktuell, kein Verlust.
2. **Nach vollständigem Rollout — Backfill.** Jetzt schreibt *jeder* Writer `new`
   mit. Backfill füllt `new`, wo es fehlt. `new` ab jetzt garantiert present &
   aktuell — immer noch nicht gelesen.
3. **Release N+1 — Read-Switch.** Erst wenn kein laufender Pod mehr nur-`old`
   schreibt, kippt die Leseautorität auf `new`. `old` einfrieren.
4. **Release N+2 — `old` löschen.**

Regel für Renames: nie „A → B in place", sondern B additiv anlegen, dual
schreiben, backfillen, A im Folge-Release entfernen.

## 8. Offene Punkte / vor Implementierung klären

- **Reichweite der Migrations-Definitionen:** manche Transforms betreffen
  brain-eigene Daten (ThinkProcess, Sessions), die nicht in `vance-shared` liegen.
  Falls ja, muss der Runner in brain sitzen **oder** anus brain auf dem Classpath
  haben. Für den Anfang treffen fast alle Migrationen shared-Documents — bei der
  ersten brain-only-Migration entscheiden.
- **Migration-Job-Form:** separater k8s-Job mit neuem Image vs. „erster neuer Pod
  migriert". Für `replicas=0` braucht es den Job (keine App läuft); für
  Maintenance-Mode reicht der lebende Pod.
- **Umzug der drei bestehenden Backfills** auf `schema_migrations` — eigener
  Track, nicht Teil des ersten Wurfs.

## 10. Implementierungsstand (2026-08-11)

Framework gebaut, Priorisierungsschritt 2 aus §9 also vorgezogen. Eine Migration
schreiben heißt jetzt: eine **einfache public Klasse** mit `up(context)` plus
**eine Zeile** in der Registry.

| Stück | Ort |
|---|---|
| SPI `SchemaMigration` (`up(ctx)`) — plain class, **keine** Bean | `vance-shared/.../schema/` |
| `SchemaMigrationContext` (MongoTemplate + migrationId + ownerId) | dito |
| Registry `SchemaMigrationService.MIGRATIONS` (`List<RegisteredMigration>`) | dito |
| Marker/Historie `SchemaMigrationDocument` (`schema_migrations`) | dito |
| Lock `SchemaMigrationLockDocument` + `SchemaMigrationLockStore` (`schema_migration_lock`) | dito |
| Engine + Boot-Trigger `SchemaMigrationService` (`@PostConstruct`) | dito |
| Ordering `SchemaMigrationOrderingPostProcessor` | dito |
| Config `SchemaMigrationProperties` (`vance.schema.*`) | dito |
| Tests | `SchemaMigrationServiceTest` (15) + `SchemaMigrationRegistryTest` (5) |

### 10.1 Versions-Modell: linear, abgeleitet

Kein `requiredDataVersion`-Feld, kein handgepflegter Zähler:

- **Gefordert** = die **letzte** Registry-Zeile.
- **Aktuell** = die **höchste** ID mit `APPLIED`-Marker.
- **Pending** = alles dazwischen.

IDs haben die Form **`YYYY-MM-DD_NNN`** (`2026-08-01_001`) — ISO-Datum plus
dreistelligen, innerhalb des Tages gezählten Counter, damit lexikographische
Ordnung = chronologische Ordnung ist. Der Counter ist **Pflicht**: eine ID-Form =
eine Vergleichsregel, und die feste Breite hält lexikographisch gleich numerisch
(`_002` vor `_010`). Der ursprünglich notierte `-b`-Suffix war schlechter — zwei
ID-Formen im selben Vergleich, und bei zweistelligem Zählen kippt die Ordnung. Marker bleiben **pro
Migration** (Historie: Dauer, `FAILED`-Breadcrumb, ausführende Klasse) — die
*Version* wird daraus abgeleitet.

**Baseline (2026-08-12):** findet der Migrator **gar keinen** Marker, läuft
nichts — jede Registry-Zeile wird als `BASELINED` gestempelt und die DB damit auf
die aktuelle Version gesetzt. Eine DB, die das Framework nie gesehen hat, gilt als
**neue** DB; ihre Collections sind vom aktuellen Code geschrieben. Ohne die Regel
liefe bei jedem Erstboot die komplette Registry als No-op durch, wachsend mit
jedem Release. Preis ist die Mehrdeutigkeit „neue DB" vs. „DB von vor dem
Framework" — dagegen steht der Anker `Migrator_2026_08_12_001_Baseline`, der
nichts tut und **vor** der ersten echten Migration ausgeliefert wurde: sein
Erstboot macht jede Bestands-DB „bekannt". Mit leerer Registry ginge das nicht,
die Version bliebe leer und das nächste Release würde seine eigene erste
Migration wegbaselinen. `BASELINED` ist ein eigener Zustand neben `APPLIED`,
damit die Historie keine Arbeit behauptet, die nie stattfand.

Zwei Sonderfälle laufen bewusst auf **WARN, nicht Boot-Fail**:

- **Marker unbekannt** (Rollback: neuerer Build hat migriert, jetzt bootet
  älterer Code): zählt trotzdem in die aktuelle Version, damit nichts doppelt
  läuft. Die Daten sind schon transformiert — nicht starten macht das nicht rückgängig.
- **Migration unterhalb der aktuellen Version nachgereicht** (Merge zweier
  Branches): läuft **nicht** mehr, wird aber laut geloggt inkl. Hinweis, sie mit
  einer ID oberhalb neu einzuhängen.

### 10.2 Ordering: der Migrator sitzt zwischen Mongo und Repositories

`SchemaMigrationOrderingPostProcessor` hängt an **jede** Spring-Data-Mongo-
Repository-Bean-Definition ein `depends-on: schemaMigrationService`; der Service
selbst hängt nur an `MongoTemplate` + Lock-Store. Damit läuft die Migration
garantiert vor der Repository-Schicht — **niemand** muss `@DependsOn` schreiben,
und die Anforderung kann in einem neuen Service nicht vergessen werden. Gematcht
wird über den Bean-Definition-Klassennamen (`MongoRepositoryFactoryBean`), nicht
über Bean-*Typen*, weil Typauflösung in einem `BeanFactoryPostProcessor` Factory-
Beans instanziieren würde; ein Rename bei Spring Data führt zu einer WARN-Zeile
statt zu stillschweigend verlorener Ordnung.

**Daraus folgt hart:** eine Migration kann **keine Beans benutzen** — zur Laufzeit
existiert die Schicht über `MongoTemplate` noch nicht. Sie bekommt
`MongoTemplate` im Context und arbeitet auf Collection-Ebene. Das ist gewollt:
genau so kann kein Service ein Enum/Feld lesen, das noch nicht migriert ist.

### 10.3 Weitere Abweichungen vom Design

- **Migratoren sind keine Spring-Beans**, sondern `Class`-Referenzen in der
  Registry, instanziiert erst wenn sie pending sind. Eine Migration wird einmal im
  Leben einer Installation gebraucht — als Bean läge sie danach für immer im
  Bean-Graph.
- **Registry-Integrität ist Build-Zeit-Sache.** `SchemaMigrationRegistryTest`
  prüft eindeutig/aufsteigend/ISO-Datum/instanziierbar; der Konstruktor prüft
  nichts mehr nachträglich. Verstoß = roter Build statt Laufzeit-Check auf jedem Boot.
- **Eigenes Lock statt `ClusterMasterStore`-Lease.** §3 nannte beides. Gewählt
  wurde eine dedizierte Ein-Zeilen-Collection, weil die Master-Election selbst
  fachliche Daten liest und Scheduler-Politik ist — die Migration darf nicht davon
  abhängen, wer Master werden *will*. Formgleich zu `ClusterMasterStore`
  (`findAndModify`-CAS, `DuplicateKeyException`-Fallthrough beim Erst-Insert).
- **Lease mit Ablaufzeit + Renew.** TTL (Default 15m) sichert gegen einen
  gestorbenen Pod, ist aber kein Zeitbudget: der Halter erneuert vor jeder
  weiteren Migration und bricht ab, wenn der Lease weg ist. Restrisiko bleibt
  eine *einzelne* Migration jenseits der TTL — deshalb ist Idempotenz Pflicht.
- **Kein Boot-Trigger in brain.** Der Trigger muss im Service selbst sitzen
  (`@PostConstruct`), sonst greift das Ordering aus §10.2 nicht. Gesteuert wird er
  per Property; anus setzt `vance.schema.migrate-on-boot: false`, weil eine
  Migration zu einem brain-Deployment gehört, nicht zum ersten CLI-Aufruf.
- **`status` ist ein Enum** (`APPLIED`/`FAILED`), nicht der lowercase-String aus
  dem §3-Snippet; Snippet oben nachgezogen.

### 10.4 Was bewusst offen bleibt

- **Kein Lese-API für den Migrationsstand.** Die Deploy-Choreografie (§4 Schritt 1)
  liest `schema_migrations` direkt aus Mongo. REST/CLI wird gebaut, wenn ein
  Aufrufer da ist.
- **Umzug der drei Bestands-Backfills** (§3) und die erste echte Migration:
  eigene Tracks. Achtung beim Umzug: die Backfills nutzen heute Services
  (`DocumentService`, `TenantService`, …) — als Framework-Migration müssen sie auf
  rohe Collection-Arbeit umgeschrieben werden (§10.2).

## 9. Reihenfolge (Priorisierung)

1. **Jetzt (billig, hoher Wert):** die Kompatibilitäts-Leiter (§6) als
   verbindliche Regel — verhindert, dass sich harte Cutover-Backfills (wie
   `TrashPathMigration`) einschleifen, die beim ersten echten Rolling-Deploy
   Daten zerlegen. Kostet nichts.
2. **Wenn Multi-Pod real wird:** das schlanke `schema_migrations`-Framework
   (named migrations + Marker + Lease) bauen, bestehende Backfills umziehen.
3. **Wenn ein Endpunkt nicht abschaltbar ist:** Maintenance-Mode (§4) und/oder
   der 3-Release-Tanz (§7).
