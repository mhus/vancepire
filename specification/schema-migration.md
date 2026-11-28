# Schema Migration — MongoDB-Datenmigrationen

> Datenmigrationen in MongoDB laufen als **benannte Java-Klassen**, die beim
> Brain-Boot **zwischen der Mongo-Infrastruktur und der Repository-Schicht**
> ausgeführt werden. Ein Marker-Dokument pro Migration, ein Lease gegen
> Parallelläufe, Fail-fast wenn die DB nicht auf den geforderten Stand kommt.
>
> Das ist **kein** Flyway/Liquibase-Port: MongoDB hat kein Schema zum Umschalten,
> gemischte Dokument-Shapes sind der Normalfall. Deshalb sind es zwei getrennte
> Zuständigkeiten — der **Migrator im Code** (hier) und die
> **Deploy-Choreografie außerhalb** (§7).
>
> Status: **Framework v1 produktiv** (2026-08-11). Registry ist noch leer; die
> drei hand-geschriebenen Boot-Backfills in `vance-brain/.../bootstrap/` sind
> noch nicht umgezogen (§10).
>
> Code: `vance-shared/src/main/java/de/mhus/vance/shared/schema/`.
> Design-Rationale und verworfene Alternativen:
> `planning/archive/schema-migration.md`.

## 1. Wann das hier zuständig ist

**Immer, wenn persistierte Daten umgeschrieben werden müssen**, weil der Code
eine andere Form erwartet als die DB enthält: ein neuer Enum-Wert, ein
umbenanntes Feld, ein verschobener Pfad-Prefix, ein Default, der nachgezogen
werden muss.

**Anti-Pattern, ab jetzt nicht mehr machen:** ein neuer `@Service` mit
`@PostConstruct`, der beim Boot jedes Pods über eine Collection läuft und sich
auf Idempotenz verlässt. Genau das sind die drei Altlasten in
`vance-brain/.../bootstrap/` (`TrashPathMigration`,
`DocumentVersionBackfillMigration`, `ToolHealthVersionBackfillMigration`) — sie
haben keinen Marker, keine Reihenfolge-Garantie gegenüber ihren Lesern und keine
Nebenläufigkeits-Sicherung. Neue Migrationen gehen in die Registry (§3).

Nicht zuständig: Änderungen, die **nur** Konfiguration betreffen (Documents unter
`_vance/...`, Settings, Recipes). Die haben ihre eigenen Mechanismen
(Bundled-Defaults-Cascade, Kits, `init-settings.yaml`).

## 2. Versions-Modell — linear und abgeleitet

Es gibt **keine** handgepflegte Versionsnummer. Alles fällt aus zwei Quellen:

| Begriff | Woraus |
|---|---|
| **Gefordert** | die **letzte** ID, die die registrierten `SchemaMigrationSource`s dieser Anwendung nennen (siehe §3a) |
| **Aktuell** | die **höchste** Migration-ID mit `APPLIED`- oder `BASELINED`-Marker in `schema_migrations` |
| **Pending** | alle Registry-IDs **oberhalb** der aktuellen Version, in Registry-Reihenfolge |

Migration-IDs haben die Form **`YYYY-MM-DD_NNN`** — ISO-Datum des Releases plus
dreistelliger Counter, innerhalb des Tages ab `_001` gezählt (`2026-08-01_001`,
`2026-08-01_002`). Dadurch ist lexikographische Ordnung gleich chronologische
Ordnung, und „aktuelle Version" ist ein direkt lesbarer Wert.

Der **Counter ist Pflicht**, auch beim einzigen Skript des Tages — nicht „nur
wenn es zwei werden". Zwei Gründe: eine einzige ID-Form heißt eine einzige
Vergleichsregel (kein Sonderfall „bar gegen suffigiert"), und die feste Breite
hält lexikographisch gleich numerisch (`_002` vor `_010`, was bei `_2`/`_10`
kippen würde).

Eine ID ist nach dem Release **unveränderlich** — sie *ist* der `_id` des
Markers. Umbenennen heißt: die Migration läuft nochmal.

### 2.1 Zwei Sonderfälle, beide WARN statt Boot-Fail

| Situation | Verhalten |
|---|---|
| DB hat einen `APPLIED`-Marker, den dieser Build **nicht kennt** (Rollback: neuerer Build hat migriert) | WARN. Der Marker zählt trotzdem in die aktuelle Version, damit nichts doppelt läuft. Die Daten sind schon transformiert — nicht starten macht das nicht rückgängig. |
| Registry enthält eine Migration **unterhalb** der aktuellen Version ohne Marker (Merge zweier Branches) | WARN mit Nennung der IDs. Sie läuft **nicht** — das Modell ist linear. Wer sie braucht, hängt sie mit einer ID oberhalb der aktuellen Version neu ein. |

Ein `FAILED`-Marker hebt die Version **nicht** — die Migration ist beim nächsten
Boot wieder pending und wird erneut versucht.

### 2.2 Baseline: eine Datenbank ohne jeden Marker

Findet der Migrator **gar keinen** Marker, läuft **nichts**. Stattdessen wird
jede Registry-Zeile als `BASELINED` gestempelt und die DB damit auf die aktuelle
Version gesetzt.

Begründung: eine Datenbank, die dieses Framework noch nie gesehen hat, ist eine
**neue** Datenbank — ihre Collections sind vom aktuellen Code geschrieben, also
haben historische Transformationen dort nichts zu tun. Ohne diese Regel würde
jeder Erstboot die komplette Registry als No-op durchlaufen, und das wächst mit
jedem Release.

`BASELINED` ist ein eigener Zustand neben `APPLIED`, kein Synonym: beide zählen
als erledigt und heben die Version, aber die Historie soll keine Arbeit
behaupten, die nie stattgefunden hat.

**Der Preis** ist eine Mehrdeutigkeit: „kein Marker" heißt entweder *neue DB*
(nichts zu tun) oder *DB von vor dem Framework* (alles zu tun) — von hier aus
sind die beiden nicht unterscheidbar, und die Regel entscheidet sich für „neu".
Deshalb steht in der Registry ein **Anker**
(`BaselineAnchorMigration`, im Brain unter `2026-08-12_001`, im Store unter
`2026-08-18_001`), der nichts tut und **vor** der ersten
echten Migration ausgeliefert wurde: sein Erstboot stempelt jede existierende
Datenbank, danach ist sie „bekannt", und alles Spätere hat eine höhere ID und
läuft. Ohne den Anker — also mit leerer Registry — bliebe die Version leer, und
das nächste Release würde erneut baselinen und seine eigene erste Migration
überspringen.

Der Anker ist der Grund, warum eine leere Registry **kein** gültiger Zustand ist,
sobald das Framework einmal ausgerollt ist.

Ein `FAILED`-Marker zählt als „schon gesehen": eine DB mit ausschließlich
fehlgeschlagenen Markern wird **nicht** baselined, sondern migriert.

**`runOnBaseline` — die Ausnahme für einen Fehlgriff, den nichts mehr
korrigiert.** Eine Registry-Zeile darf markiert werden
(`new Registered(id, Klasse.class, /*runOnBaseline*/ true)`), womit sie
beim Baseline-Lauf **ausgeführt** statt nur gestempelt wird — unter der
gewöhnlichen Lease und **vor** dem Stempeln der übrigen Zeilen (danach lägen
alle IDs auf oder unter der aktuellen Version, und `applyAll` überspränge sie).
Der Default bleibt `false`.

Wann es gerechtfertigt ist: wenn das Raten „neue DB" **nicht rückholbar** ist.
Der Fall, der dahintersteht, ist eine Datenbank, die den Anker nie gesehen hat —
ein wiederhergestelltes Backup, ein Staging-Dump, eine pausierte Installation.
Ist die Migration dort der einzige Schreiber eines Werts, den der laufende Code
inzwischen anders liest, bringt das nichts später wieder in Ordnung: kein
zweiter Boot versucht es erneut, und keine Bedienhandlung im Produkt fasst den
Wert an. Genau das ist passiert — eine pre-Framework-DB wurde gebaselined und
behielt `lifecycleType = EPHEMERAL`, wodurch Scheduler und Hooks nie wieder
platziert wurden, ohne jede Selbstheilung.

Die beiden Fehler sind **nicht symmetrisch**: `true` zu sagen kostet eine
No-op-Query auf einer wirklich neuen Datenbank; `false` fälschlich stehen zu
lassen kostet eine still fehlkonfigurierte Installation. Ein Default wird daraus
trotzdem nicht — die Zeile muss auf einer leeren Datenbank billig **und**
idempotent sein, und die meisten sind weder kritisch noch gratis.

Der Boot sagt es deutlich: eine WARN-Zeile nennt die Migrationen, die trotz
Baseline liefen, und die abschließende Zeile zählt gestempelte gegen
ausgeführte.

## 3. Eine Migration schreiben

Zwei Schritte, nichts zu registrieren außer einer Zeile.

**1. Die Klasse** — `de.mhus.vance.shared.schema.migrations`, Namensschema
`Migrator_<ID_mit_Underscores>_<WasSieTut>` (die ID gespiegelt, damit man vom
`migrationClass`-Feld des Markers direkt zur Datei greppt), `public` mit `public`
No-Arg-Konstruktor (neues Package braucht ein `package-info.java` mit
`@NullMarked`):

```java
public final class Migrator_2026_08_01_001_NewSecretSettingsType implements SchemaMigration {

    @Override
    public void up(SchemaMigrationContext context) {
        MongoTemplate mongo = context.mongoTemplate();
        Query stale = Query.query(Criteria.where("type").is(SettingType.PASSWORD)
                .and("key").in(REFERENCED_KEYS));
        UpdateResult result = mongo.updateMulti(
                stale, new Update().set("type", SettingType.HIDDEN), SettingDocument.class);
        log.info("Re-typed {} setting(s) PASSWORD -> HIDDEN", result.getModifiedCount());
    }
}
```

**2. Die Registry-Zeile** in `SchemaMigrationService`, unten angehängt:

```java
// in BrainSchemaMigrations bzw. StoreSchemaMigrations — nicht mehr im Service
private static final List<Registered> MIGRATIONS = List.of(
        new Registered("2026-08-01_001", Migrator_2026_08_01_001_NewSecretSettingsType.class));
```

Migratoren sind **bewusst keine Spring-Beans**: eine Migration wird einmal im
Leben einer Installation gebraucht, als Bean läge sie danach für immer im
Bean-Graph. Sie werden über die `Class`-Referenz instanziiert, **erst wenn sie
pending sind**.

### 3.1 Die zwei harten Regeln für den Migrations-Body

1. **Idempotent.** `up()` muss zweimal laufen können. Der Marker macht einen
   zweiten Lauf unwahrscheinlich, nicht unmöglich (gestohlenes Lease eines
   abgestürzten Pods, Retry nach Teilfehler). Deshalb **selbst-leernde Filter**
   (`type: OLD`, `field exists: false`) statt „alle zählen, dann alle
   umschreiben".
2. **Keine Spring-Beans.** Zur Laufzeit der Migration existiert die Schicht über
   `MongoTemplate` noch nicht (§4). Es gibt `MongoTemplate` im Context und damit
   Collection-Ebene — **kein** `DocumentService`, `TenantService`,
   `SettingService`. Das ist die bewusste Gegenleistung für die
   Reihenfolge-Garantie. Wer Cascade-Logik eines Services braucht, schreibt sie
   als rohe Query nach oder gehört nicht in eine Migration.

Der Kontrakt ist klein:

```java
record SchemaMigrationContext(MongoTemplate mongoTemplate, String migrationId, String ownerId)
```

Werfen bricht den ganzen Lauf ab und lässt den Boot scheitern — das ist das
gewünschte Verhalten für eine Migration, die nicht durchlaufen kann.

## 3a. Wer welche Migrationen mitbringt

Die **Maschinerie** ist geteilt, die **Liste** nicht. Lease, Marker, Baseline
und die Einordnung vor der Repository-Schicht sind Eigenschaften von „Spring
auf Mongo" — der Kit-Store benutzt dieselbe Klasse. Die Migrationen selbst
aber schreiben *bestimmte* Collections um: die des Brains reichen an
`documents` und `settings`, die des Stores an `store_*`.

Deshalb liefert jede Anwendung ihre eigene Liste über die SPI
`SchemaMigrationSource`:

| Quelle | Modul | Datenbank |
|---|---|---|
| `BrainSchemaMigrations` | `vance-shared`, Paket `braindb` | Brain (Brain + Addons) |

**Die Quelle gehört zur Datenbank, nicht zum Prozess.** Die Brain-Liste liegt
in `vance-shared`, weil anus dieselbe Datenbank fährt und `vance-brain` nicht
kennt — und weil die umgeschriebenen Collections dort definiert sind. Ein
Addon mit eigenen Collections darf eine zweite Quelle beisteuern; gemischt
wird nach ID.

**Nicht** in einem Unterpaket der Maschinerie. Wer `de.mhus.vance.shared.schema`
scannt, um den Mechanismus zu leihen, würde eine dort liegende Deklaration
mitnehmen — beim ersten Versuch geschah genau das, und der Store hätte die
Brain-Registry gegen seine eigene Datenbank gefahren.

Drei Dinge scheitern beim Boot statt später:

| | |
|---|---|
| Keine Quelle registriert | „nichts zu tun" und „niemand gefragt" sehen gleich aus, und nur eines ist harmlos |
| Eine Quelle ohne Einträge | dasselbe, benannt |
| Zwei Quellen mit derselben ID | IDs *sind* die Versionsskala; eine der beiden liefe nie |

Das ist die **Umkehrung** der Regel bei `StorageReferenceSource`: dort löscht
Schweigen, hier überspringt es. Beides zeigt in dieselbe Richtung — der
Ausgang eines Fehlers muss laut sein.

## 3b. Wem die Datenbank gehört

Seit Brain und Store dieselbe Blob-Ablage und dieselbe Migrations-Maschinerie
benutzen, scheitert ein falscher Connection-String **nicht mehr von selbst**:
Beide fänden Collections, die sie kennen. Der Brain-Orphan-Sweep liefe über
die Release-Blobs des Stores, der Store-Migrator stempelte seine IDs auf die
Zeitachse des Brains.

`DatabaseIdentityGuard` schreibt deshalb beim ersten Kontakt eine Zeile
`database_identity` (`owner: brain | store`) und vergleicht sie bei jedem
weiteren Start. Passt sie nicht, endet der Boot mit FATAL, bevor ein einziges
Dokument geschrieben wird.

Der Besitzer kommt aus einer Bean (`DatabaseOwner`), **nicht** aus einer
Property: Der Fehler, um den es geht, ist eine kopierte Konfigurationsdatei —
eine Kennung, die in derselben Datei steht, würde mitkopiert und dem Fehler
zustimmen.

**Bestandsdatenbanken.** Eine Kennung kann man erst prüfen, wenn es sie gibt;
jede Datenbank, die älter ist als diese Schranke, ist unbeansprucht, und ohne
weiteres Zutun würde der erste startende Prozess sie für sich eintragen — auch
der falsche. Genau das ist beim ersten Versuch passiert (der Store hat eine
Brain-Datenbank beansprucht und dort leere `store_*`-Collections plus einen
fremden Migrations-Marker hinterlassen). Deshalb nennt jeder Besitzer über
`foreignCollections()` ein paar Collections, die *nur die anderen* anlegen;
sind sie da, wird nicht beansprucht, sondern abgebrochen. Die Liste muss nicht
vollständig sein — sie muss die Datenbanken erwischen, die es wirklich gibt.

## 4. Reihenfolge-Garantie

`DatabaseGateOrderingPostProcessor` (ein `BeanFactoryPostProcessor`) hängt an
**jede** Spring-Data-Mongo-Repository-Bean-Definition ein `depends-on` auf die
Schranken, die der Kontext mitbringt: `databaseIdentityGuard` und
`schemaMigrationService`. Beide sind einzeln optional — der Auslieferungsdienst
trägt die Schranke ohne den Migrator. Der Migrator selbst hängt per
`@DependsOn` an der Schranke: eine Datenbank umzuformen, bevor man weiß, wem
sie gehört, wäre die schlechtestmögliche Reihenfolge dieser beiden Fragen.

```
MongoTemplate / MongoDatabaseFactory
        ↓
DatabaseIdentityGuard    ← @PostConstruct: ist das überhaupt unsere Datenbank?
        ↓
SchemaMigrationService   ← @PostConstruct: hier laufen die Migrationen
        ↓
alle Mongo-Repositories
        ↓
alle Services, Controller, Caches, Boot-Loader
```

Damit gilt: **kein Service liest je eine Form, die noch nicht migriert ist** —
und **niemand muss `@DependsOn` schreiben**. Die Anforderung kann in einem neuen
Service nicht vergessen werden.

Gematcht wird über den Bean-Definition-Klassennamen
(`MongoRepositoryFactoryBean`), nicht über Bean-*Typen*: Typauflösung in einem
`BeanFactoryPostProcessor` würde Factory-Beans instanziieren. Sollte Spring Data
die Klasse umbenennen, kommt eine WARN-Zeile statt stillschweigend verlorener
Ordnung.

## 5. Nebenläufigkeit

| Fall | Wer löst es |
|---|---|
| **neu gegen neu** — N Pods booten gleichzeitig | dieses Framework: Lease in `schema_migration_lock` + Marker pro Migration |
| **alt gegen neu** — ein alter Pod schreibt noch die alte Form | **nicht** dieses Framework, sondern die externe Deploy-Choreografie (§7) |

Ablauf eines Laufs:

1. Marker lesen, aktuelle Version bestimmen, Pending ableiten.
2. Ist nichts pending → **fertig, ohne den Lock anzufassen**. (Deshalb ist der
   Lauf auch als manueller Ops-Trigger auf einem laufenden System gefahrlos.)
3. Lease per `findAndModify`-CAS nehmen. Hält ein anderer Pod ihn, wird
   gewartet — er erledigt die Arbeit womöglich für uns (Normalfall beim
   Scale-up). Kommt der Lease bis `lock-wait` nicht → **Boot-Fail**: dass die DB
   den geforderten Stand erreicht hat, ist dann nicht belegt.
4. Unter dem Lease **Marker erneut lesen** (ein Vorgänger-Pod kann Teile erledigt
   haben), dann in Reihenfolge anwenden. Lease wird **zwischen** den Migrationen
   erneuert; ist er weg, wird abgebrochen statt parallel migriert.
5. Lease freigeben (auch im Fehlerfall).

Die Lease-TTL (Default 15 min) sichert gegen einen **abgestürzten** Pod, sie ist
kein Zeitbudget für den Lauf. Eine *einzelne* Migration jenseits der TTL kann den
Lease verlieren — genau darum ist Idempotenz Pflicht (§3.1).

## 6. Kompatibilitäts-Leiter (verbindliche Konvention)

Jede Schema-Änderung fällt in genau eine Stufe. Das ist die eigentliche
Versicherung — **nicht** der Migrator:

| Stufe | Was zu tun ist |
|---|---|
| **additiv** (neues Feld, neue Collection) | **frei**, keine Zeremonie. Nur tolerantes Lesen: Defaults, `@JsonAlias`, keine `FAIL_ON_UNKNOWN_PROPERTIES` |
| **breaking, Downtime ok** | Deployment quiesced vorher (`replicas=0`), dann migrieren. Kein Live-Backfill → Lost-Update definitorisch ausgeschlossen |
| **breaking, Zero-Downtime Pflicht** | 3-Release-Dual-Write-Tanz: alt bleibt Autorität, neu additiv mitschreiben, backfillen, erst im Folge-Release Lese-Autorität kippen, dann alt löschen. **Erst bauen, wenn ein Endpunkt wirklich nicht abschaltbar ist** |

**Regel für Renames:** nie „A → B in place", sondern B additiv anlegen, dual
schreiben, backfillen, A im Folge-Release entfernen.

Ein neuer Enum-**Wert** wird **angehängt, nie eingeschoben** — falls irgendwo
nach Ordinal serialisiert wird, bleibt die Reihenfolge stabil.

## 7. Verhältnis zum Deployment

Der Migrator koordiniert seinen eigenen Rollout **nicht**. Er migriert immer und
vertraut darauf, dass die Vorbedingung draußen hergestellt wurde:

- **Non-breaking:** stumpfes Rolling-Update, der Migrator läuft additiv auf den
  neuen Pods. Deckt die große Mehrheit der Releases.
- **Breaking:** das Deploy-Tooling quiesced die Alt-Schreiber **vorher**, dann
  neue Pods hoch — der erste migriert gegen eine ruhende DB, der Rest überspringt
  via Marker.

Der Migrationsstand wird dafür direkt aus `schema_migrations` gelesen; es gibt
(noch) kein REST-/CLI-Surface (§10).

## 8. Collections

`schema_migrations` — ein Dokument pro Migration, Marker **und** Historie:

```
{ _id:            "2026-08-01_001",                // Migration-ID
  status:         "APPLIED" | "BASELINED" | "FAILED",  // APPLIED/BASELINED = erledigt
  migrationClass: "de.mhus…Migrator_2026_08_01_…",
  appliedAt:      ISODate,
  appliedByPod:   "<host>/<uuid8>",
  durationMs:     1234,
  error:          "IllegalStateException: …" }     // nur bei FAILED
```

`database_identity` — genau eine Zeile (`_id: "identity"`), siehe §3b:

```
{ _id: "identity", owner: "brain" | "store", claimedAt: ISODate, claimedBy: "<host>" }
```

`schema_migration_lock` — genau eine Zeile (`_id: "global"`), Migrationen sind
pro Datenbank:

```
{ _id: "global", owner: "<host>/<uuid8>", acquiredAt: ISODate, expiresAt: ISODate }
```

Bewusst **nicht** der `cluster_master`-Lease: die Master-Election ist
Scheduler-Politik und liest selbst fachliche Daten — eine Migration darf nicht
davon abhängen, wer Master werden *will*.

## 9. Konfiguration & Boot-Verhalten

`vance.schema.*`:

| Property | Default | Wirkung |
|---|---|---|
| `migrate-on-boot` | `true` | Lauf beim Context-Start. `false` übergibt den Lauf der externen Choreografie — der Prozess bootet dann gegen eine möglicherweise nicht migrierte DB. |
| `lock-ttl` | `15m` | Lease-Dauer; Sicherung gegen abgestürzte Pods |
| `lock-wait` | `5m` | Wartezeit auf einen fremden Lease, dann Boot-Fail |
| `lock-poll-interval` | `2s` | Poll-Intervall beim Warten |

Boot-Ausgänge:

| Ergebnis | Verhalten |
|---|---|
| nichts pending | Millisekunden-No-op, DEBUG-Log, kein Lock-Zugriff |
| Migrationen angewandt | INFO mit IDs und neuer Version |
| ein anderer Pod war schneller | INFO, kein eigener Lauf |
| Migration wirft | `FAILED`-Marker (best effort) + `SchemaMigrationException` → **Context-Fail, Brain wird nicht ready** |
| Lease verloren / Wartezeit abgelaufen | `SchemaMigrationException` → Context-Fail |

Fail-fast ist gleichzeitig das **Kompatibilitäts-Gate**: ein separates
Read-only-Gate braucht es nicht.

## 10. Bewusst draußen

- **Kein `down()` / kein Rollback.** Eine Rückwärts-Migration ist bei gemischten
  Shapes kaum korrekt formulierbar; der Weg zurück ist ein Restore oder eine neue
  Vorwärts-Migration.
- **Kein Lese-API** (REST/CLI) für den Migrationsstand — das Deploy-Tooling liest
  `schema_migrations` direkt. Kommt, wenn ein Aufrufer da ist.
- **Keine Config-File-Migrationen** (Liquibase-Stil). Klassen sind mächtiger und
  brauchen kein zweites Format.
- **Registry-Integrität wird im Test geprüft**, nicht auf jedem Boot:
  `SchemaMigrationRegistryTest` sichert eindeutige, aufsteigende,
  ISO-datierte und instanziierbare Einträge. Verstoß = roter Build.
- **Umzug der drei Bestands-Backfills** (§1) ist ein eigener Track. Achtung: die
  nutzen heute Services und müssen dafür auf rohe Collection-Arbeit umgeschrieben
  werden (§3.1).
