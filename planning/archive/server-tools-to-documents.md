# ServerTool → Document-System — Migrations-Plan

> Tool-Konfiguration (heute eigene Mongo-Collection `server_tools`) auf das
> generische Document-System umstellen — analog zu Scheduler, Recipes,
> Skills, Hooks. Vorbedingung für die Anbindung neuer externer Tools
> (Slack/Jira/Google via Remote-MCP, SMTP als nativer Factory): wir wollen
> keinen weiteren Code an die alte Architektur knüpfen.
>
> **Scope:** ausschließlich Storage- und Loader-Schicht. Kein neues Tool,
> keine Engine-Änderung, keine UI-Erweiterung (Admin-Controller bleibt
> formal als REST-Surface, schreibt aber Documents statt
> `ServerToolDocument`).

## 0. Motivation (kurz)

- **Konsistenz:** Recipes, Skills, Hooks, Scheduler liegen schon als YAML in
  `_vance/<kind>/<name>.yaml`. ServerTool ist der einzige Tenant-Config-Typ
  mit eigener Mongo-Collection.
- **Kit-Export/Import wird einfacher:** der Kit-Code hat heute einen
  expliziten Sonderpfad für Tools (`tools/`-Bundle-Verzeichnis,
  `applyTools()`, `writeTools()`, eigenes `toolFromSpec`/`toolToMap`-
  Mapping). Nach der Umstellung sind Tools normale Documents — der
  Sonderpfad entfällt komplett, ein Slack-Kit-Repo legt einfach
  `documents/server-tools/slack.yaml` ab.
- **Code-Schrumpf:** `ServerToolDocument`, `ServerToolRepository`,
  `ServerToolBootstrapService`, `BundledServerToolRegistry` werden
  entweder gelöscht oder dünner. Im Kit-Code: `applyTools()` /
  `writeTools()` / `toolFromSpec()` / `toolToMap()` / `TOOLS_DIR`-Konstante
  weg.
- **Performance neutral bis besser:** wir bauen einen Project-Bootstrap-
  Loader mit `Map<projectId, Map<name, ResolvedTool>>` im Memory; Lookups
  werden zu `Map.get()` (heute: `findByTenantIdAndProjectIdAndName()` →
  Mongo-Roundtrip pro Tool-Call).

**Keine Datenmigration nötig** — das System ist noch nicht live. Bundled
Defaults und Tenant-Configs entstehen ab Schritt B direkt als YAML-
Documents; bestehende `server_tools`-Einträge in Dev-Mongos werden
verworfen (manuell drop).

## 1. Architektur-Entscheidungen

### D1 — In-Memory-Cache pro Project, nicht jedes Mal frisch parsen

`RecipeLoader` und `SkillLoader` parsen YAML **bei jedem Read frisch** (sie
verlassen sich auf den Mongo-Roundtrip-Cost zu dominieren YAML-Parse).
Für ServerTool ist die Lookup-Frequenz **deutlich** höher (jeder Tool-Call
im LLM-Turn), und die Tool-Materialisierung ist teuer (REST-Pack baut
OpenAPI-Schema, MCP-Pack hält Connections).

Deshalb: eigener **`ServerToolRegistry`** als Spring-Bean mit
`Map<RegistryKey, ProjectScope>` wobei
```
RegistryKey      = (tenantId, projectId)
ProjectScope     = Map<name, ResolvedTool> + Cascade-Snapshot
ResolvedTool     = { name, type, description, parameters, labels, enabled,
                     primary, disabledSubTools, defaultDeferred, source,
                     materialized: Tool|Pack }
```

Bootstrap beim Project-Start (analog `SchedulerProjectLifecycleListener`).
Reload-Trigger: explizites `refreshOne(tenant, project, name)` /
`refreshProject(tenant, project)` — gleicher Mechanismus wie Scheduler.
Kein Document-Change-Listener — der Admin-Controller ruft `refresh*`
nach jedem Write selbst auf (das ist auch heute schon das Pattern in
`SchedulerController`).

### D2 — Pack-Cache wandert von `ServerToolService` in `ServerToolRegistry`

Heute: `ServerToolService.packCache: Map<String, PackCacheEntry>` mit Key
= Mongo-Doc-ID, Invalidation auf `updatedAt`. Nach Umstellung: Key wird
`DocumentDocument.id` der YAML-Datei, Invalidation auf
`DocumentDocument.updatedAt`. Pack-Cache-Eintrag liegt aber sinnvoll
**direkt in der `ResolvedTool`** im Registry — dann ist Registry-Reload
und Pack-Invalidation derselbe Schritt.

### D3 — Cascade-Semantik bleibt 1:1

`enabled=false` stoppt die Cascade (Project bricht weitere Suche in
`_tenant`/Bundled ab). Diese Semantik lebt heute in
`ServerToolService.lookup()` Z. 92–95/100–102; wandert wortgleich in
`ServerToolRegistry.lookup()`.

Wichtig: `DocumentService.lookupCascade()` macht **kein** automatisches
Cascade-Stop bei `enabled=false`. Das Semantik-Bit ist in unserem
Loader, nicht im DocumentService — also müssen wir nach dem Cascade-
Listing den `enabled`-Filter selbst nachziehen.

### D4 — YAML-Pfad-Layout

Analog zu Scheduler (`_vance/scheduler/<name>.yaml`):

```
<project>/server-tools/<name>.yaml       # Project-Override
_vance/server-tools/<name>.yaml          # Tenant-Default
classpath:vance-defaults/server-tools/<name>.yaml   # Bundled (DocumentService picks up automatisch via Resource-Fallback)
```

`name` im YAML-Frontmatter bleibt der fachliche Key; Dateiname **muss**
gleich `name` sein (Konvention wie Scheduler). Validierung beim Write.

### D5 — YAML-Schema

```yaml
name: my_tool             # required, == filename ohne .yaml
type: mcp_server          # required, ToolFactory.typeId()
description: "…"          # required
enabled: true             # default true; false stoppt Cascade
primary: false            # default false
labels: ["slack","comm"]  # optional
disabledSubTools: []      # optional
defaultDeferred: false    # default false
parameters:               # typ-spezifisch, validiert via factory.parametersSchema()
  transport: HTTP
  endpoint: "https://…/mcp"
  auth: { type: bearer, token: "{{secret:slack.token}}" }
```

Audit-Felder (`createdAt`/`updatedAt`/`createdBy`/`version`) **fallen weg**
— die liegen schon im `DocumentDocument`. Wir lesen sie bei Bedarf von
dort.

## 2. Bestandsaufnahme (Referenz)

Konkrete Datei:Zeile-Hinweise, die der Refactor anfasst:

| Was | Wo (heute) |
|---|---|
| ServerToolDocument | `vance-shared/src/main/java/de/mhus/vance/shared/servertool/ServerToolDocument.java` (15 Felder) |
| ServerToolRepository | `vance-shared/.../servertool/ServerToolRepository.java` |
| ServerToolService | `vance-brain/.../servertool/ServerToolService.java` (Cascade Z. 92–95, 100–102; PackCache Z. 61, 186–193, Invalidation Z. 279, 287) |
| ServerToolBootstrapService | `vance-brain/.../servertool/ServerToolBootstrapService.java` (Z. 31–58 — idempotenter System-Tool-Seed) |
| BundledServerToolRegistry | `vance-brain/.../servertool/BundledServerToolRegistry.java` (Z. 28, 45 — lädt `server-tools.yaml` Classpath-Resource) |
| ServerToolAdminController | `vance-brain/.../servertool/ServerToolAdminController.java` (5 Endpoints Z. 47–195) |
| Pack-Cache | `ServerToolService` Z. 61, 186–193 |
| Scheduler-Blueprint | `vance-shared/.../scheduler/SchedulerLoader.java` + `SchedulerProjectLifecycleListener` Z. 32–40 + `SchedulerService.bootstrapProject()` Z. 106 |

## 3. Ziel-Architektur

```
ServerToolAdminController   (REST CRUD)
     │ (validate + write YAML via DocumentService)
     ▼
DocumentService             (generischer Storage)
     ▲
     │ (load + parse + cascade)
ServerToolLoader            (neu, analog SchedulerLoader)
     ▲
     │
ServerToolRegistry          (neu, in-memory cache + materialized tools)
     ▲
     │
ToolDispatcher / ServerToolService   (Lookup-Konsumenten)
```

Verantwortlichkeiten:

- **ServerToolLoader** (in `vance-brain`, neu):
  - `loadOne(tenant, project, name): Optional<ServerToolConfig>` via
    `DocumentService.lookupCascade()`
  - `loadAll(tenant, project): List<ServerToolConfig>` via
    `DocumentService.listByPrefixCascade("server-tools/")`
  - `validateYaml(name, yaml): ServerToolConfig` (Pre-Write-Sanity-Check:
    YAML parsebar, `name`/`type`/`description` vorhanden, `type` ist ein
    bekannter `ToolFactory.typeId()`). **Kein Pre-Write-Check** gegen
    `factory.parametersSchema()` — falsche Parameter führen beim Lookup
    zu klarer Fehlermeldung der jeweiligen Factory (Lazy-Failure ist
    akzeptiert; gleicher Stil wie heute schon)
  - Reine YAML→DTO-Schicht, kein Materialisieren von Tools

- **ServerToolRegistry** (neu, ersetzt das Repository-Cascade-Stück von
  `ServerToolService`):
  - Hält `Map<(tenant,project), ProjectScope>` mit materialisierten
    `ResolvedTool`s
  - `lookup(tenant, project, name): Optional<Tool>` — Cascade mit
    `enabled=false`-Stop, `__`-Pack-Separator, Permission-aware
  - `listAll(tenant, project): List<Tool>`
  - `findByLabel(tenant, project, label): List<Tool>`
  - `bootstrapProject(tenant, project)` (vom Lifecycle-Listener gerufen)
  - `refreshOne(tenant, project, name)` / `refreshProject(tenant, project)`
    (vom AdminController nach Write/Delete gerufen)
  - Pack-Cache lebt **in der `ResolvedTool`** — Reload reicht zur
    Invalidation, kein separater Cache

- **ServerToolService** (überlebt, dünner):
  - Hält die `ToolFactory`-Registry (`listTypes`, `findType`) — diese
    Aufgabe **nicht** in die Registry/Loader mischen
  - `create/update/delete`-API wird Pass-Through auf `DocumentService` +
    `ServerToolLoader.validateYaml()` + `Registry.refreshOne()`
  - `lookup`/`listAll`/`findByLabel` delegieren an `Registry`
  - Bleibt die zentrale Anlauf-API für Konsumenten — kein Konsumenten-
    Code muss umgeschrieben werden

- **ServerToolProjectLifecycleListener** (neu, analog
  `SchedulerProjectLifecycleListener`):
  - `@EventListener(ProjectEnginesStartRequested)` →
    `registry.bootstrapProject(tenant, project)`

## 4. Bundled Defaults — Pfad

Heute: `BundledServerToolRegistry` lädt **eine einzige** Classpath-Resource
`server-tools.yaml` mit Liste aller Built-ins, und `ServerToolBootstrapService`
seedet pro Tenant in Mongo.

Ziel: pro Built-in eine eigene Datei
`vance-brain/src/main/resources/vance-defaults/server-tools/<name>.yaml`.
`DocumentService.lookupCascade()` greift automatisch auf
`vance-defaults/<path>` als Resource-Fallback zu, **kein** Seed in Mongo
mehr nötig. Tenant-Override entsteht nur, wenn der Tenant explizit ein
YAML in `_vance/server-tools/` schreibt.

`BundledServerToolRegistry` und `ServerToolBootstrapService` werden
gelöscht. Das `server-tools.yaml`-Sammeldokument wird in einzelne
YAMLs aufgesplittet (Schritt B in §8).

## 5. Kit-Import-Anpassung

Der Kit-Code in `vance-brain/.../kit/` behandelt Tools heute als
expliziten Sonderfall — Quellen aus der Bestandsaufnahme:

| Datei:Zeile | Was |
|---|---|
| `KitInstaller.java:63` | `TOOLS_DIR = "tools"` Bundle-Verzeichnis-Konstante |
| `KitInstaller.java:169–186` | `scanBuildTree()` parsed `tools/*.tool.yaml` separat |
| `KitInstaller.java:324–361` | `applyTools()` ruft `serverToolService.findDocument/create/update` |
| `KitInstaller.java:364–391` | `toolFromSpec()` mappt YAML-Map → `ServerToolDocument` |
| `KitExporter.java:180–206` | `writeTools()` schreibt `tools/*.tool.yaml` aus `ServerToolDocument` |
| `KitExporter.java:208–224` | `toolToMap()` umgekehrtes Mapping |
| `KitImportTest.java:54,187,214,366` | testet `tools/echo_tool.tool.yaml`-Import |
| `ScriptedToolKitTest.java:138–182` | installiert Scripted Tool via Kit-Pfad |

**Nach dem Refactor entfällt das alles** — Tools sind normale Documents.
Vorgehen:

1. **Im Kit-Bundle-Schema:** `tools/*.tool.yaml` wird zu
   `documents/server-tools/*.yaml`. Konvention: der Bundle-Author legt
   die Tool-YAML im normalen `documents/`-Ordner ab, der existierende
   generische Document-Import (`KitInstaller` für `documents/` —
   ungefähr Z. 100, 169) übernimmt 1:1.
2. **`TOOLS_DIR`-Konstante, `applyTools`, `writeTools`,
   `toolFromSpec`, `toolToMap` und der ganze ServerToolService-
   Injektions-Strang in `KitInstaller`/`KitExporter` werden gelöscht**.
3. **`KitImportTest.java` und `ScriptedToolKitTest.java`** werden auf
   das neue Layout migriert: das Test-Fixture-Kit packt seine Tool-
   Fixture als `documents/server-tools/echo_tool.yaml` (statt
   `tools/echo_tool.tool.yaml`). Test-Assertions, die heute
   `serverToolService.findDocument(...)` nach Install prüfen, prüfen
   stattdessen `serverToolService.lookup(...)` (was nach dem Refactor
   sowieso die kanonische API ist) — funktional dasselbe.
4. **Bestehende Test-Fixtures unter `qa/kits/`** (test-kit-v1, test-kit-v2,
   parent-kit) werden auf das neue Layout umgestellt. Da das System
   noch nicht live ist, gibt es **keine** externen Kit-Repos, deren
   Layout-Bruch wir kommunizieren müssten.

**Validierung:** `KitImportTest` + `ScriptedToolKitTest` müssen nach der
Migration grün laufen, ohne dass im Test-Code Wissen über das alte
`tools/`-Verzeichnis stehenbleibt.

## 6. Pack-Cache-Umbau

Heute (Z. 61, 186–193): `Map<docId, PackCacheEntry(timestamp, tools)>`,
Invalidation auf `updatedAt`-Vergleich, manuelles Evict auf Write.

Neu: `ResolvedTool.materialized` hält das gebaute Tool oder Pack
direkt. Reload des Project-Scopes ersetzt den Eintrag — Invalidation =
Reload, kein separater Cache.

**Achtung MCP-Connection-Pool:** `McpToolPackFactory` hält einen
`McpConnectionPool` über `pool.acquire(document, bootstrap)`, key by
doc-id. Der Pool muss bei Reload des betroffenen Tools die alte
Connection schließen — ist auch heute schon nötig (wenn jemand die
URL eines MCP-Servers ändert). Wir geben dem Pool eine
`release(docId)`-Methode (falls noch nicht da) und rufen sie aus
`Registry.refreshOne()` bevor die neue `ResolvedTool` materialisiert
wird.

## 7. ServerToolAdminController

REST-Pfade bleiben **wortgleich** (Web-UI muss nicht geändert werden):

| Endpoint | Methode | Was ändert sich intern |
|---|---|---|
| `/admin/server-tool-types` | GET | unverändert (delegiert an `ServerToolService.listTypes()`) |
| `/admin/projects/{p}/server-tools` | GET | liest aus `Registry.listAll()` statt Repository |
| `/admin/projects/{p}/server-tools/{n}` | GET | liest aus `Registry` |
| `/admin/projects/{p}/server-tools/{n}` | PUT | `Loader.validateYaml()` → `DocumentService.upsertText()` → `Registry.refreshOne()` |
| `/admin/projects/{p}/server-tools/{n}` | DELETE | `DocumentService.delete()` → `Registry.refreshOne()` |

DTO `ServerToolWriteRequest` und Response-DTO bleiben gleich (zur Web-UI
hin); Mapping passiert im Controller (DTO ↔ YAML).

Permission-Check via `RequestAuthority.enforce(Action.ADMIN, Resource.Project(...))`
bleibt unverändert.

## 8. Tests

Pro neuer Klasse mindestens ein Unit-Test (Mockito, kein Spring-Context):

- `ServerToolLoaderTest` — `validateYaml` mit gültigem/ungültigem YAML,
  unbekanntem `type`, fehlenden Pflichtfeldern; `loadAll` mit
  Cascade-Snapshot inkl. `enabled=false`-Stop.
- `ServerToolRegistryTest` — Bootstrap aus mehreren Projects, `lookup`-
  Cascade, Pack-Separator `__`, Reload-Idempotenz, MCP-Pool-Release bei
  Reload.
- `ServerToolLegacyMigrationServiceTest` — Migration-Idempotenz,
  Conflict-Skip, Bundled-Default-Skip-Heuristik, Marker-Doc.

Integrationstest: **opt-in**, nur wenn Bug entsteht — der bestehende
`qa/ai-test/` deckt End-to-End ab, dort sollte das ohne Anpassung grün
bleiben.

## 9. Reihenfolge der Schritte (Einzel-PRs/Commits)

Klein halten, jeder Schritt soll alleine kompilieren + bestehende Tests
grün lassen. Nicht in einem großen Commit.

**Schritt A — Loader + Registry parallel zum Bestand**
- `ServerToolConfig`-DTO in `vance-api` (oder `vance-shared`, weil
  serverseitig; je nach Convention — Scheduler-Configs liegen in
  `vance-shared`, also dort)
- `ServerToolLoader` + Unit-Tests
- `ServerToolRegistry` als Spring-Bean, **noch nicht** in den Lookup-
  Pfad gehängt — nur konstruierbar und testbar
- Bestehende Pfade unverändert. Ziel: grünes Build, nichts ist live.

**Schritt B — Bundled Defaults als YAMLs**
- `vance-defaults/server-tools/<name>.yaml` für jeden heutigen Built-in
  anlegen (ein Auswurfs-Script aus `BundledServerToolRegistry` reicht)
- `ResourceFallback` in `DocumentService.lookupCascade()` bereits
  vorhanden — also automatisch aktiv, sobald wir vom Loader lesen
- Built-ins werden so doppelt vorhanden (Mongo + Resource), aber das
  schadet nichts — Mongo gewinnt im Cascade

**Schritt C — Registry in den Lookup-Pfad einhängen**
- `ServerToolService.lookup/listAll/findByLabel` delegieren an
  `Registry`, Daten liest die Registry direkt via `Loader.loadAll()`
  aus dem DocumentService (keine Legacy-Brücke nötig, weil keine
  Daten zu erhalten sind)
- Pack-Cache wandert in `ResolvedTool`
- MCP-Pool-Release in Refresh-Pfad einbauen
- `ServerToolProjectLifecycleListener` registriert sich, ruft
  `registry.bootstrapProject()`
- `ServerToolService.create/update/delete` schreiben über
  `DocumentService.upsertText/delete` + `Registry.refreshOne()`
- Alle bestehenden Tests müssen grün bleiben (außer denen, die direkt
  gegen das Repository asserten — die werden auf Registry/Loader
  umgeschrieben)

**Schritt D — Kit-Code entrümpeln**
- `KitInstaller`: `TOOLS_DIR`, `applyTools()`, `toolFromSpec()`,
  `ServerToolService`-Injektion löschen; `scanBuildTree()` lässt
  `tools/`-Ordner unbeachtet (oder gibt Warnung aus, falls noch
  vorhanden)
- `KitExporter`: `writeTools()`, `toolToMap()`,
  `ServerToolService`-Injektion löschen
- `KitImportTest` + `ScriptedToolKitTest` + Fixtures unter `qa/kits/`
  auf `documents/server-tools/<name>.yaml` umstellen
- `KitImportTest` und `ScriptedToolKitTest` müssen grün laufen

**Schritt E — Altcode entfernen**
- `ServerToolDocument`, `ServerToolRepository`,
  `ServerToolBootstrapService`, `BundledServerToolRegistry` löschen
- Bundled `server-tools.yaml`-Sammeldokument löschen (Schritt B hat
  alle Einzel-YAMLs unter `vance-defaults/server-tools/` angelegt)
- `server_tools`-Collection auf Dev-Mongos **manuell droppen**
  (`db.server_tools.drop()`) — kein Migrations-Script, weil keine
  produktiven Daten

**Schritt F — Doku**
- `readme/server-tools-config.md` schreibt das neue Layout
- `specification/`-Stelle, die ServerTool beschreibt (falls existent)
  aktualisieren
- `specification/public/kits.md` Tool-Sektion aktualisieren: Tools sind
  Documents unter `server-tools/<name>.yaml`, kein eigener `tools/`-
  Ordner mehr

## 10. Was NICHT Teil dieses Refactors ist

- **Slack/Jira/Google/SMTP-Anbindung.** Erst nach Abschluss dieses
  Refactors angehen. Dann sind das nur noch Config-YAMLs (Remote-MCP)
  bzw. eine einzige neue `ToolFactory("smtp")`.
- **UI-Polish für strukturiertes Tool-Editing.** Web-UI bleibt
  unverändert auf den REST-Endpoints des `ServerToolAdminController`;
  Frage „YAML-Editor vs. strukturiertes Form" wird separat entschieden.
- **OAuth-Flow für Remote-MCP / REST-API-Auth.** Eigener Plan + Spec-
  Erweiterung. Vorgegebene Eckpunkte (vom User für den Folge-Plan
  festgelegt — hier nur als Vermerk, **nicht** in v1 dieses Refactors):
    - OAuth-Dance läuft in der **Web-UI**, nicht im Brain-Backend
    - Resultierender Token wird **als User-Setting** vom Typ Password
      gespeichert (verschlüsselt im bestehenden Settings-Vault)
    - Scope: **ein Token pro User+Tenant**, nicht pro Projekt — Tools
      über Projekte hinweg teilen sich denselben Token
    - Tool-Configs referenzieren den Token via `{{secret:…}}`-Resolution
      (Mechanismus existiert schon) — Resolver muss auf den User-Setting-
      Scope erweitert werden
  Bis dahin reicht die aktuelle `{{secret:…}}`-Resolution mit statischen
  API-Tokens aus den Tenant-Settings.
- **Foot-Symmetrie** (lokales MCP via Foot-Client). Existierender
  `ClientTool`-Mechanismus reicht; Pack-Symmetrie kommt erst, wenn ein
  konkreter Bedarf da ist (User-spezifischer lokaler MCP-Server).
- **Sub-Tool-Override in Cascade** (Overlay-Type). Wer in einem Project
  ein einzelnes Sub-Tool eines `_tenant`-Packs deaktivieren will, muss
  das Pack heute duplizieren. Akzeptiert für v1 — `*_overlay`-Type ist
  Folgearbeit, falls Schmerz konkret wird.

## 11. Risiken

- **MCP-Connection-Lifecycle bei Reload:** wenn `release(docId)` im Pool
  unsauber implementiert ist, leaken wir Subprocess-/HTTP-Verbindungen
  bei jedem Edit. **Mitigation:** Unit-Test, der nach 100 Reloads in
  einer Schleife prüft, dass der Pool-Size konstant bleibt.
- **Cascade-Stop-Semantik anders interpretieren:** wenn der Loader nach
  `listByPrefixCascade` den `enabled`-Filter falsch nachzieht, könnten
  disabled Tools sichtbar werden oder umgekehrt nie auflösen.
  **Mitigation:** dedizierter `ServerToolRegistryTest` mit allen vier
  Cascade-Kombinationen (Project-enabled, Project-disabled, _tenant-
  enabled, _tenant-disabled).
- **Performance bei großen Tenants:** Bootstrap lädt alle Tools eines
  Projects in einem Rutsch. Bei 200+ Tools mit jeweiligem Pack-Build
  (MCP-handshake, OpenAPI-Parse) kann der Project-Start spürbar werden.
  **Mitigation:** Pack-Materialisierung **lazy** machen — `ResolvedTool`
  hält nur die `ServerToolConfig`, materialisiert erst auf `lookup()`.
  (Falls beim Test der Bootstrap doch schon teure Calls macht, das
  Design dann lazy bauen.)
- **Kit-Test-Fixtures unter `qa/kits/`** vergessen umzustellen — dann
  läuft `KitImportTest` weiter, asserted aber gegen den alten
  `tools/`-Pfad. **Mitigation:** Schritt D bricht ohne grünen
  `KitImportTest` nicht ab; Code-Review prüft Fixture-Layout.

## 12. Aufwand

Grobe Schätzung:
- Schritt A (Loader + Registry + DTO + Tests): ~½ Tag
- Schritt B (Bundled YAMLs splitten): ~1 h
- Schritt C (Registry einhängen, Pack-Cache umhängen, MCP-Pool-Release,
  Service-Writes auf DocumentService umstellen): ~½ Tag
- Schritt D (Kit-Code entrümpeln + Test-Fixtures + KitImportTest /
  ScriptedToolKitTest umstellen): ~½ Tag
- Schritt E (Altcode löschen + dev-Mongo droppen): ~½ h
- Schritt F (Doku, inkl. `specification/public/kits.md`-Update): ~1 h

Summe: ~1,5–2 Tage. Größter Aufwand sitzt in der MCP-Pool-Release-
Sauberkeit, im Cascade-Test und im Kit-Test-Fixture-Umbau.
