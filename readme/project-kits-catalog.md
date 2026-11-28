# Project-Kits-Catalog

> Praxis-Anleitung zum Befüllen und Benutzen der Tenant-weiten
> Project-Kits-Liste. Konzept + Schema:
> `readme/project-kits-catalog.md`.
> Implementations-Plan: `readme/project-kits-catalog.md`.

## TL;DR

1. Brain starten (`mvn -pl vance-brain spring-boot:run`).
2. Catalog wird bei jeder neu angelegten Tenant automatisch kopiert
   (siehe Spec §5).
3. Im Web-UI Scopes-Editor erscheint das **Kit**-Dropdown im
   *Neues Projekt*-Dialog; in Foot via `/kit-list` + `/project-create
   --kit <name>`; in Eddie via Tool-Calls `kit_list` + `project_create`.

---

## 1. Wo lebt der Catalog?

Eine YAML-Datei pro Tenant:

```
tenant=<tenantName>, project=_tenant, path=config/project-kits.yaml
```

Format (Spec §3):

```yaml
version: 1
kits:
  - name: base/research
    title: Research Base
    description: General-purpose research kit with web-search tools
    source:
      url: https://github.com/mhus/vance-kits.git
      path: kits/research
      branch: main
```

Der `name` ist der Lookup-Key (frei wählbarer String, `/` erlaubt).
`source` ist ein `KitInheritDto` — dieselbe Form wie beim
`kit install`-Pfad ([`specification/public/kits.md`](../specification/public/kits.md) §6.1).

## 3. Source-Repo-Konvention

Der Catalog wird aus `kits/`-Subdirs eines Git-Repos gebaut. Jedes
Sub-Verzeichnis mit einer `kit.yaml` ergibt einen Eintrag. Optionale
Overrides:

```yaml
# kits/catalog.yaml im Source-Repo
overrides:
  research:                       # = subdir-name
    name: base/research           # Catalog-Lookup-Name (default: subdir)
    title: Research Base
    description: Web-search research
  dev-java:
    name: base/dev/java
    title: Java Development
```

Fehlt `catalog.yaml`, wird der Subdir-Name als `name` und `title`
verwendet. Damit lässt sich auch ein vorhandenes Mono-Repo mit Kits
ohne Anpassung importieren.

## 4. Verwendung beim Project-Create

### Foot CLI

```
/project-create my-research --kit base/research
```

Ohne `--kit` wird kein Kit installiert. Unbekannter Name lässt den
Befehl fehlschlagen, bevor das Projekt angelegt wird.

`/kit-list` zeigt die verfügbaren Catalog-Einträge.

### Web-UI (Scopes-Editor)

Im *Neues Projekt*-Dialog erscheint ein **Kit**-Dropdown. Erste Option
ist *Kein Kit*; danach die Catalog-Einträge mit Title als Label.
Misslingt der Kit-Install nach dem Project-Save (z.B. Source-Repo
offline), erscheint eine Warning-Toast `Project created, but kit
install failed: <reason>` — das Projekt bleibt angelegt, der Operator
kann später manuell installieren.

### Eddie

```
kit_list() → { kits: [{ name, title, description }] }
project_create({ name: "my-research", kitName: "base/research" })
```

`kit_list` liefert nur Name/Title/Description (keine Git-URLs — die
sollen den LLM-Kontext nicht zumüllen). Eddie wählt den passenden
Eintrag selbst aus dem User-Wunsch („leg ein Java-Projekt an") und
übergibt den Catalog-Namen an `project_create`. Bei Kit-Install-Fehler
ist der Fehler im Tool-Result, das Projekt bleibt angelegt (Eddie
informiert den User).

## 5. Bootstrap-Mechanik

Bei jedem `HomeBootstrapService.ensureVance(tenantId)` (= bei jedem
Login pro Tenant) ruft Brain
`projectKitsCatalogService.seedFromSystemTenant(tenantId)`. Wirkt nur,
wenn:

- Target-Tenant ≠ `_tenant` (System-Tenant ist Quelle, nicht Senke),
- System-Tenant-Catalog existiert,
- Target-Catalog **noch nicht** existiert,
- Target-Projekt `_tenant` schon provisioniert ist.

Trifft eine dieser Bedingungen nicht zu, ist die Operation ein
No-Op. Damit ist der Seed idempotent und greift auch für Tenants, die
*vor* der ersten Befüllung angelegt wurden.

## 6. Tests

| Test | Inhalt |
|---|---|
| `ProjectKitsCatalogServiceTest` (`vance-shared`) | YAML-Roundtrip, Validation, Seed-Logik mit Mock-`DocumentService`. |
| `HomeBootstrapServiceTest.ensureVance_*` | Bestätigt, dass `seedFromSystemTenant` bei jedem `ensureVance` aufgerufen wird. |
| `KitCatalogScanServiceTest` (`vance-brain`) | Lokales Git-Repo via JGit `init` + Scan; mit/ohne `kits/catalog.yaml`-Overrides. |
| `ProjectKitInstallerTest` (`vance-brain`) | Catalog-Lookup, Resolution-Fehler, Delegation an `KitService.importKit` mit `mode=INSTALL`. |

## 7. Was NICHT da ist

- Kein Werkzeug zum Befüllen oder Aktualisieren des Catalogs (die Admin-Shell von Vancetope gibt es hier nicht);
  der Catalog ist das Dokument `_vance/config/project-kits.yaml`.
- Kein Versions-Pinning per Lockfile — `branch`/`commit` im Catalog ist die einzige Pin-Stufe.
