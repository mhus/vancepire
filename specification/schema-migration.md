# Schema Migration — MongoDB Data Migrations

> Data migrations in MongoDB run as **named Java classes** that are executed at
> brain boot **between the Mongo infrastructure and the repository layer**.
> One marker document per migration, a lease against parallel runs, fail-fast if the DB
> does not reach the required state.
>
> This is **not** a Flyway/Liquibase port: MongoDB has no schema to switch,
> mixed document shapes are the normal case. That is why there are two separate
> responsibilities — the **migrator in code** (here) and the
> **deploy choreography outside** (§7).
>
> Status: **framework v1 productive** (2026-08-11). The registry is still empty; the
> three hand-written boot backfills in `vance-brain/.../bootstrap/` have not
> been moved over yet (§10).
>
> Code: `vance-shared/src/main/java/de/mhus/vance/shared/schema/`.
> Design rationale and rejected alternatives:
> `planning/archive/schema-migration.md`.

## 1. When this is responsible

**Whenever persisted data has to be rewritten** because the
code expects a different form than the DB contains: a new enum value, a
renamed field, a moved path prefix, a default that has to be
caught up.

**Anti-pattern, not to be done any more:** a new `@Service` with
`@PostConstruct` that runs over a collection at the boot of every pod and relies on
idempotence. That is exactly the three legacy items in
`vance-brain/.../bootstrap/` (`TrashPathMigration`,
`DocumentVersionBackfillMigration`, `ToolHealthVersionBackfillMigration`) — they
have no marker, no ordering guarantee relative to their readers and no
concurrency protection. New migrations go into the registry (§3).

Not responsible: changes that concern **only** configuration (documents under
`_vance/...`, settings, recipes). They have their own mechanisms
(bundled-defaults cascade, kits, `init-settings.yaml`).

## 2. Version model — linear and derived

There is **no** hand-maintained version number. Everything falls out of two sources:

| Term | From what |
|---|---|
| **Required** | the **last** ID named by the registered `SchemaMigrationSource`s of this application (see §3a) |
| **Current** | the **highest** migration ID with an `APPLIED` or `BASELINED` marker in `schema_migrations` |
| **Pending** | all registry IDs **above** the current version, in registry order |

Migration IDs have the form **`YYYY-MM-DD_NNN`** — ISO date of the release plus a
three-digit counter, counted within the day from `_001` (`2026-08-01_001`,
`2026-08-01_002`). This makes lexicographic order equal to chronological
order, and "current version" is a directly readable value.

The **counter is mandatory**, even for the only script of the day — not "only
when there are two". Two reasons: a single ID form means a single
comparison rule (no special case "bare versus suffixed"), and the fixed width
keeps lexicographic equal to numeric (`_002` before `_010`, which would
flip with `_2`/`_10`).

An ID is **immutable** after the release — it *is* the `_id` of the
marker. Renaming means: the migration runs again.

### 2.1 Two special cases, both WARN instead of boot fail

| Situation | Behavior |
|---|---|
| The DB has an `APPLIED` marker that this build **does not know** (rollback: a newer build migrated) | WARN. The marker still counts into the current version so that nothing runs twice. The data is already transformed — not starting does not undo that. |
| The registry contains a migration **below** the current version without a marker (merge of two branches) | WARN naming the IDs. It does **not** run — the model is linear. Whoever needs it re-attaches it with an ID above the current version. |

A `FAILED` marker does **not** raise the version — the migration is pending again at the next
boot and is tried again.

### 2.2 Baseline: a database without any marker

If the migrator finds **no** marker at all, **nothing** runs. Instead
every registry row is stamped `BASELINED` and the DB is thereby set to the current
version.

Rationale: a database that has never seen this framework is a
**new** database — its collections were written by the current code, so
historical transformations have nothing to do there. Without this rule
every first boot would run through the complete registry as a no-op, and that grows with
every release.

`BASELINED` is a state of its own next to `APPLIED`, not a synonym: both count
as done and raise the version, but the history should not claim work that
never took place.

**The price** is an ambiguity: "no marker" means either *new DB*
(nothing to do) or *DB from before the framework* (everything to do) — from here
the two are indistinguishable, and the rule decides for "new".
That is why the registry contains an **anchor**
(`BaselineAnchorMigration`, in the brain under `2026-08-12_001`, in the store under
`2026-08-18_001`) that does nothing and was shipped **before** the first
real migration: its first boot stamps every existing
database, after that it is "known", and everything later has a higher ID and
runs. Without the anchor — that is, with an empty registry — the version would stay empty, and
the next release would baseline again and skip its own first migration.

The anchor is the reason why an empty registry is **not** a valid state
once the framework has been rolled out.

A `FAILED` marker counts as "already seen": a DB with only
failed markers is **not** baselined but migrated.

**`runOnBaseline` — the exception for a mistake that nothing
corrects any more.** A registry row may be marked
(`new Registered(id, Class.class, /*runOnBaseline*/ true)`), whereupon it is
**executed** during the baseline run instead of merely stamped — under the
ordinary lease and **before** stamping the remaining rows (afterwards all
IDs would lie at or below the current version, and `applyAll` would skip them).
The default stays `false`.

When it is justified: when guessing "new DB" is **not retrievable**.
The case behind it is a database that never saw the anchor —
a restored backup, a staging dump, a paused installation.
If the migration there is the only writer of a value that the running code
now reads differently, nothing puts it right later: no
second boot tries again, and no operating action in the product touches the
value. Exactly that happened — a pre-framework DB was baselined and
kept `lifecycleType = EPHEMERAL`, so the scheduler and hooks were never placed
again, without any self-healing.

The two errors are **not symmetric**: saying `true` costs a
no-op query on a truly new database; wrongly leaving `false` in place
costs a silently misconfigured installation. It does not become a default anyway
— the row must be cheap **and** idempotent on an empty database, and
most are neither critical nor free.

The boot says it clearly: a WARN line names the migrations that ran despite
baseline, and the final line counts stamped against
executed.

## 3. Writing a migration

Two steps, nothing to register except one line.

**1. The class** — `de.mhus.vance.shared.schema.migrations`, naming scheme
`Migrator_<ID_with_underscores>_<WhatItDoes>` (the ID mirrored so that one can grep from the
`migrationClass` field of the marker straight to the file), `public` with a `public`
no-arg constructor (a new package needs a `package-info.java` with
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

**2. The registry line** in `SchemaMigrationService`, appended at the bottom:

```java
// in BrainSchemaMigrations or StoreSchemaMigrations — no longer in the service
private static final List<Registered> MIGRATIONS = List.of(
        new Registered("2026-08-01_001", Migrator_2026_08_01_001_NewSecretSettingsType.class));
```

Migrators are **deliberately not Spring beans**: a migration is needed once in the
life of an installation, as a bean it would lie in the bean graph forever after. They are
instantiated via the `Class` reference, **only once they are
pending**.

### 3.1 The two hard rules for the migration body

1. **Idempotent.** `up()` must be able to run twice. The marker makes a
   second run unlikely, not impossible (stolen lease of a
   crashed pod, retry after a partial failure). Therefore **self-emptying filters**
   (`type: OLD`, `field exists: false`) instead of "count all, then rewrite
   all".
2. **No Spring beans.** At the runtime of the migration the layer above
   `MongoTemplate` does not exist yet (§4). There is `MongoTemplate` in the context and thus
   collection level — **no** `DocumentService`, `TenantService`,
   `SettingService`. That is the deliberate price for the
   ordering guarantee. Whoever needs the cascade logic of a service writes it
   as a raw query or does not belong in a migration.

The contract is small:

```java
record SchemaMigrationContext(MongoTemplate mongoTemplate, String migrationId, String ownerId)
```

Throwing aborts the whole run and makes the boot fail — that is the
desired behavior for a migration that cannot run through.

## 3a. Who brings which migrations

The **machinery** is shared, the **list** is not. Lease, marker, baseline
and the placement before the repository layer are properties of "Spring
on Mongo" — the kit store uses the same class. The migrations themselves
however rewrite *specific* collections: those of the brain reach
`documents` and `settings`, those of the store `store_*`.

Therefore each application supplies its own list via the SPI
`SchemaMigrationSource`:

| Source | Module | Database |
|---|---|---|
| `BrainSchemaMigrations` | `vance-shared`, package `braindb` | brain (brain + addons) |

**The source belongs to the database, not to the process.** The brain list lies
in `vance-shared` because anus runs the same database and does not know `vance-brain` —
and because the rewritten collections are defined there. An
addon with collections of its own may contribute a second source; mixed
by ID.

**Not** in a subpackage of the machinery. Whoever scans `de.mhus.vance.shared.schema`
to borrow the mechanism would take along a declaration lying there —
on the first attempt exactly that happened, and the store would have run
the brain registry against its own database.

Three things fail at boot instead of later:

| | |
|---|---|
| No source registered | "nothing to do" and "nobody asked" look the same, and only one of them is harmless |
| A source without entries | the same, named |
| Two sources with the same ID | IDs *are* the version scale; one of the two would never run |

That is the **reversal** of the rule at `StorageReferenceSource`: there silence
deletes, here it skips. Both point in the same direction — the outcome of an error
must be loud.

## 3b. Who owns the database

Since brain and store use the same blob storage and the same migration machinery,
a wrong connection string **no longer fails by itself**:
both would find collections they know. The brain orphan sweep would run over
the store's release blobs, the store migrator would stamp its IDs onto the
brain's timeline.

`DatabaseIdentityGuard` therefore writes a row `database_identity` (`owner: brain | store`)
on first contact and compares it at every
further start. If it does not match, the boot ends with FATAL before a single
document is written.

The owner comes from a bean (`DatabaseOwner`), **not** from a
property: the error at issue is a copied configuration file —
an identifier standing in the same file would be copied along and would agree with the error.

**Existing databases.** An identifier can be checked only once it exists;
every database older than this barrier is unclaimed, and without
further action the first process to start would register it for itself — the wrong one too. That is exactly what
happened on the first attempt (the store claimed a
brain database and left empty `store_*` collections plus a
foreign migration marker there). Therefore every owner names via
`foreignCollections()` a few collections that *only the others* create;
if they are there, it does not claim but aborts. The list does not have to be
complete — it has to catch the databases that really exist.

## 4. Ordering guarantee

`DatabaseGateOrderingPostProcessor` (a `BeanFactoryPostProcessor`) attaches to
**every** Spring Data Mongo repository bean definition a `depends-on` on the
barriers that the context brings: `databaseIdentityGuard` and
`schemaMigrationService`. Both are individually optional — the delivery service
carries the barrier without the migrator. The migrator itself hangs via
`@DependsOn` on the barrier: reshaping a database before knowing who owns
it would be the worst possible order of these two questions.

```
MongoTemplate / MongoDatabaseFactory
        ↓
DatabaseIdentityGuard    ← @PostConstruct: is this our database at all?
        ↓
SchemaMigrationService   ← @PostConstruct: the migrations run here
        ↓
all Mongo repositories
        ↓
all services, controllers, caches, boot loaders
```

Thus the following holds: **no service ever reads a shape that is not yet migrated** —
and **nobody has to write `@DependsOn`**. The requirement cannot be forgotten in a new
service.

Matching is done via the bean definition class name
(`MongoRepositoryFactoryBean`), not via bean *types*: type resolution in a
`BeanFactoryPostProcessor` would instantiate factory beans. Should Spring Data
rename the class, a WARN line appears instead of silently lost
ordering.

## 5. Concurrency

| Case | Who solves it |
|---|---|
| **new against new** — N pods boot at the same time | this framework: lease in `schema_migration_lock` + marker per migration |
| **old against new** — an old pod still writes the old shape | **not** this framework, but the external deploy choreography (§7) |

Sequence of a run:

1. Read markers, determine current version, derive pending.
2. If nothing is pending → **done, without touching the lock**. (That is why the
   run is also harmless as a manual ops trigger on a running system.)
3. Take the lease via `findAndModify` CAS. If another pod holds it, wait —
   it may be doing the work for us (normal case on
   scale-up). If the lease does not come within `lock-wait` → **boot fail**: that the DB
   has reached the required state is then not proven.
4. Under the lease **read markers again** (a predecessor pod may have done parts),
   then apply in order. The lease is renewed **between** the migrations; if it is gone,
   the run aborts instead of migrating in parallel.
5. Release the lease (also in the failure case).

The lease TTL (default 15 min) protects against a **crashed** pod, it is
not a time budget for the run. A *single* migration beyond the TTL can lose the
lease — exactly why idempotence is mandatory (§3.1).

## 6. Compatibility ladder (binding convention)

Every schema change falls into exactly one stage. That is the actual
insurance — **not** the migrator:

| Stage | What to do |
|---|---|
| **additive** (new field, new collection) | **free**, no ceremony. Only tolerant reading: defaults, `@JsonAlias`, no `FAIL_ON_UNKNOWN_PROPERTIES` |
| **breaking, downtime ok** | Deployment quiesced beforehand (`replicas=0`), then migrate. No live backfill → lost update excluded by definition |
| **breaking, zero downtime mandatory** | 3-release dual-write dance: old stays authority, write new additively alongside, backfill, only in the follow-up release flip the read authority, then delete old. **Build only when an endpoint really cannot be switched off** |

**Rule for renames:** never "A → B in place", but create B additively, write
dually, backfill, remove A in the follow-up release.

A new enum **value** is **appended, never inserted** — in case anything
is serialized by ordinal somewhere, the order stays stable.

## 7. Relation to deployment

The migrator does **not** coordinate its own rollout. It always migrates and
trusts that the precondition was established outside:

- **Non-breaking:** a plain rolling update, the migrator runs additively on the
  new pods. Covers the large majority of releases.
- **Breaking:** the deploy tooling quiesces the old writers **beforehand**, then
  new pods up — the first migrates against a resting DB, the rest skips
  via marker.

The migration state is read for this directly from `schema_migrations`; there is
(not yet) a REST/CLI surface (§10).

## 8. Collections

`schema_migrations` — one document per migration, marker **and** history:

```
{ _id:            "2026-08-01_001",                // migration ID
  status:         "APPLIED" | "BASELINED" | "FAILED",  // APPLIED/BASELINED = done
  migrationClass: "de.mhus…Migrator_2026_08_01_…",
  appliedAt:      ISODate,
  appliedByPod:   "<host>/<uuid8>",
  durationMs:     1234,
  error:          "IllegalStateException: …" }     // only on FAILED
```

`database_identity` — exactly one row (`_id: "identity"`), see §3b:

```
{ _id: "identity", owner: "brain" | "store", claimedAt: ISODate, claimedBy: "<host>" }
```

`schema_migration_lock` — exactly one row (`_id: "global"`), migrations are
per database:

```
{ _id: "global", owner: "<host>/<uuid8>", acquiredAt: ISODate, expiresAt: ISODate }
```

Deliberately **not** the `cluster_master` lease: the master election is
scheduler policy and itself reads domain data — a migration must not depend
on who *wants* to become master.

## 9. Configuration & boot behavior

`vance.schema.*`:

| Property | Default | Effect |
|---|---|---|
| `migrate-on-boot` | `true` | Run at context start. `false` hands the run to the external choreography — the process then boots against a possibly unmigrated DB. |
| `lock-ttl` | `15m` | Lease duration; protection against crashed pods |
| `lock-wait` | `5m` | Wait time for a foreign lease, then boot fail |
| `lock-poll-interval` | `2s` | Poll interval while waiting |

Boot outcomes:

| Result | Behavior |
|---|---|
| nothing pending | millisecond no-op, DEBUG log, no lock access |
| migrations applied | INFO with IDs and new version |
| another pod was faster | INFO, no run of its own |
| migration throws | `FAILED` marker (best effort) + `SchemaMigrationException` → **context fail, brain does not become ready** |
| lease lost / wait time expired | `SchemaMigrationException` → context fail |

Fail-fast is at the same time the **compatibility gate**: a separate
read-only gate is not needed.

## 10. Deliberately outside

- **No `down()` / no rollback.** A backward migration can hardly be formulated correctly with mixed
  shapes; the way back is a restore or a new
  forward migration.
- **No read API** (REST/CLI) for the migration state — the deploy tooling reads
  `schema_migrations` directly. Comes when there is a caller.
- **No config-file migrations** (Liquibase style). Classes are more powerful and
  need no second format.
- **Registry integrity is checked in the test**, not at every boot:
  `SchemaMigrationRegistryTest` ensures unique, ascending,
  ISO-dated and instantiable entries. Violation = red build.
- **Moving the three existing backfills** (§1) is a track of its own. Note: they
  use services today and must be rewritten to raw collection work for that
  (§3.1).
