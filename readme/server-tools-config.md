# Server-Tools — Storage als Documents

> Status: implementiert ab 2026-05-19. Verschiebt die Server-Tool-
> Konfiguration aus einer eigenen Mongo-Collection in den generischen
> Document-Store (`server-tools/<name>.yaml`). Migrations-Plan:
> [`planning/archive/server-tools-to-documents.md`](../planning/archive/server-tools-to-documents.md).

## Wo lebt eine Tool-Config?

Identisches Layout für alle drei Cascade-Tiers:

```
<project>/server-tools/<name>.yaml          # Project-Override
_vance/server-tools/<name>.yaml             # Tenant-Default
classpath:vance-defaults/server-tools/      # Bundled (Resource-Fallback)
   <name>.yaml
```

`DocumentService.lookupCascade` löst Project → `_tenant` → Resource in dieser
Reihenfolge auf — gleicher Mechanismus, den Recipes/Skills/Hooks/Scheduler
schon nutzen. Es gibt **keine** separate Mongo-Collection für Tools mehr.

## YAML-Schema

```yaml
name: my_tool             # optional — muss zum Dateinamen passen, wenn angegeben
type: mcp_server          # required, ToolFactory.typeId()
description: "…"          # required
enabled: true             # default true; false stoppt die Cascade
primary: false            # default false
labels: ["slack","comm"]  # optional
disabledSubTools: []      # optional (Multi-Tool-Packs)
defaultDeferred: false    # default false (Multi-Tool-Packs)
parameters:               # type-specifisch, validiert lazy von der Factory
  transport: HTTP
  url: "https://…/mcp"
  auth: { type: bearer, token: "{{secret:slack.token}}" }
```

Audit-Felder (`createdAt`/`updatedAt`/`createdBy`) leben auf dem
darunterliegenden `DocumentDocument` und werden bei Bedarf von dort
gelesen.

## Architektur-Layer

```
ToolDispatcher / Recipe-Resolver / Admin-REST
        │
        ▼
ServerToolService          (Lookup-Fassade + Built-in-Fallback)
        │
        ▼
ServerToolRegistry         (in-memory per Project, lazy-bootstrap)
        │
        ▼
ServerToolLoader           (YAML → ServerToolConfig)
        │
        ▼
DocumentService.lookupCascade / listByPrefixCascade
```

- **ServerToolLoader** (`vance-shared/.../servertool/`): liest YAML-Dokumente,
  cascade-aware oder pro Layer (für Insights). Sanity-Check beim Write:
  YAML muss parsen, `name`/`type`/`description` müssen vorhanden sein. Der
  type-spezifische `parameters`-Check passiert lazy beim Lookup — falsche
  Config führt zu einer klaren Factory-Fehlermeldung.
- **ServerToolRegistry** (`vance-brain/.../servertool/`): Spring-Bean,
  hält `Map<(tenant,project), ProjectScope>` mit lazy-materialisierten
  `ResolvedTool`s. Bootstrap beim Project-Start
  (`ServerToolProjectLifecycleListener` auf `ProjectEnginesStartRequested`)
  und lazy-on-demand. `refreshOne` nach Document-Edit invalidiert
  Factory-seitige Caches (z.B. MCP-Connection-Pool).
- **ServerToolService**: Lookup-API für Konsumenten + CRUD-Pfad für Admin/
  WS-Handler. Lookups delegieren an Registry, Writes laufen über
  `DocumentService.upsertText`.

## Bundled Defaults

Ein YAML pro Tool unter
`vance-brain/src/main/resources/vance-defaults/server-tools/`. Die
Resource-Layer-Cascade in `DocumentService` zieht sie automatisch ein,
wenn weder `_tenant` noch das User-Projekt etwas zum gleichen Namen
sagen. Tenant-Overrides entstehen, sobald ein Tenant ein YAML unter
`_vance/server-tools/` schreibt.

## Kit-Integration

Tools sind nichts Besonderes im Kit-Layout — sie reisen als Documents:

```
my-kit/
  kit.yaml
  documents/
    server-tools/
      slack.yaml
      jira.yaml
  settings/
    slack.token.yaml
```

Der Kit-Installer schreibt sie über den normalen `documents/`-Pfad. Eine
zusätzliche Sonderbehandlung (früher: `tools/<name>.tool.yaml` +
`applyTools()`) existiert nicht mehr. Nach dem Document-Write ruft der
Installer `ServerToolRegistry.refreshOne(...)` für jeden Pfad unter
`server-tools/`, damit die laufende Brain-Instanz die neuen Tools sofort
sieht ohne Project-Reboot.

## Admin-REST

Endpoint-Pfade unverändert (Web-UI muss nicht angepasst werden):

| Methode | Pfad |
|---|---|
| GET | `/brain/{tenant}/admin/server-tool-types` |
| GET | `/brain/{tenant}/admin/projects/{project}/server-tools` |
| GET | `/brain/{tenant}/admin/projects/{project}/server-tools/{name}` |
| PUT | `/brain/{tenant}/admin/projects/{project}/server-tools/{name}` |
| DELETE | `/brain/{tenant}/admin/projects/{project}/server-tools/{name}` |

Intern schreibt der Controller seit dem Refactor über `DocumentService`
statt eine Repository-Schicht; das Verhalten an der API-Grenze
ist identisch.

## Migration aus dem alten Layout

System war noch nicht live — keine Mongo-Migration. Lokale Dev-Instanzen
mit Daten in der alten `server_tools`-Collection können sie verwerfen:

```javascript
db.server_tools.drop()
```

Kit-Repos, die noch ein altes `tools/*.tool.yaml`-Layout shippen, müssen
auf `documents/server-tools/<name>.yaml` umgestellt werden — der
Installer ignoriert den alten `tools/`-Ordner stillschweigend.
