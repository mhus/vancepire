# Umsetzungsplan: Foreign Document Access (`foreign_*`)

Spec: `specification/public/foreign-document-access.md`.

Ziel: `cross_doc_*` → `foreign_*` überführen und um den Read-Pfad + Copy-in-die-Gegenrichtung erweitern. Read-only-Garantie fällt aus der Permission, nicht aus der Tool-Auswahl.

## Ausgangslage (Code-Ist)

- `vance-brain/.../brain/tools/kinds/CrossDocListProjectsTool.java` — Name `cross_doc_list_projects`, nutzt `projectService.listReadableBy(...)`.
- `.../kinds/CrossDocCopyTool.java` — Name `cross_doc_copy`, Param `targetProjectId`, Ziel via `projectService.findByTenantAndName`, blockt SYSTEM-Projekte, enforced `Action.CREATE` auf Ziel.
- `.../kinds/CrossDocMoveTool.java` — Name `cross_doc_move`, copy-then-trash, `Action.DELETE` Quelle + `Action.CREATE` Ziel.
- Diese Tools sind **nicht** engine-role-gated, nur `deferred()` + über Recipe-`allowedTools` freigeschaltet.
- Shared-Helfer: `KindToolSupport` (documentSelectorProperties, loadDocument, enforceDocRead/enforceDocWrite), `EddieContext.resolveProject` (Projekt-Auflösung + harter READ-Enforce).
- `DocumentService` (vance-shared) ist projekt-agnostisch, alle Lese-/Such-/Create-Methoden nehmen `tenantId`+`projectId` explizit: `findByPath`, `findById`, `readContent`, `listByProject`, `listByFolder`, `searchProjectDocuments`, `create`/`createText`.
- `ProjectService.listReadableBy(tenantId, subject)` filtert pro Projekt via `PermissionService.check(... Action.READ)`. `SYSTEM_NAME_PREFIX = "_"`.

## Schritte

### S1 — Read-Tools neu (additive, kein Bruch)
Neue `@Component`-Tools in `vance-brain/.../brain/tools/kinds/` (bzw. `.../tools/document/` analog zum bestehenden Read-Cluster):

1. `ForeignDocListTool` (`foreign_doc_list`) — Param `projectId` (Pflicht), `folder?`. Auflösung Zielprojekt + `Project READ` enforce (analog `EddieContext.resolveProject` mit explizitem `projectId`). Listet über `DocumentService.listByProject`/`listByFolder`. Blendet `_vance/…`-Pfade aus.
2. `ForeignDocSearchTool` (`foreign_doc_search`) — Param `projectId`, `query`, `limit?`. `Project READ`. Nutzt `DocumentService.searchProjectDocuments`/`searchProjectDocumentsMeta`. Kein RAG. `_vance/…` gefiltert.
3. `ForeignDocReadTool` (`foreign_doc_read`) — Param `projectId`, `path`|`id`. `Project READ` + `Document READ`. `readContent`.

Gemeinsamer Helfer für „fremdes Projekt auflösen + READ enforce + `_`-System-Projekt ablehnen" — kleine private Methode oder Erweiterung in `KindToolSupport`, damit die drei Tools + copy/move sie teilen. Kein Duplizieren des Enforce-Blocks.

### S2 — Rename `cross_doc_*` → `foreign_*`
- `CrossDocListProjectsTool` → `ForeignProjectListTool`, Name `foreign_project_list`. Optionalen `query`-Param ergänzen (Filter auf Name/Title über die `listReadableBy`-Ergebnisse; ohne `query` = alle). `_`-System-Projekte weiter ausgeschlossen (macht `listReadableBy` bereits, verifizieren).
- `CrossDocCopyTool` → `ForeignDocCopyTool`, Name `foreign_doc_copy`. Signatur auf `fromProjectId, fromPath, toProjectId?, toPath?` umstellen: `toProjectId` default = `ctx.projectId()` (aktuelles Projekt), `toPath` default = `fromPath`. Enforce `READ` auf `fromProjectId` (neu!) + `CREATE` auf Ziel (bleibt). Frische Kopie, kein Lineage, `WriteReason.USER`.
- `CrossDocMoveTool` → `ForeignDocMoveTool`, Name `foreign_doc_move`. Analoge Signatur. `READ`+`DELETE` Quelle + `CREATE` Ziel.

Klassen-Rename inkl. Datei-Rename; alte Tool-Namen entfallen ersatzlos (keine Alias-Phase — interne Recipes/Manuals ziehen mit).

### S3 — Recipes & Manuals nachziehen
- Grep über `vance-brain/src/main/resources/vance-defaults/**` nach `cross_doc_` (Recipe-`allowedToolsAdd`, Manual-Hooks) → auf `foreign_*` umstellen.
- Arthur-Recipe(s): `allowedToolsAdd` um `foreign_project_list`, `foreign_doc_list`, `foreign_doc_search`, `foreign_doc_read`, `foreign_doc_copy` ergänzen — **nicht** `foreign_doc_move`.
- Eddie/Trillian-Recipes: die drei ex-`cross_doc_*` (jetzt `foreign_doc_copy`/`_move`/`foreign_project_list`) plus die neuen Read-Tools nach Bedarf.
- Ggf. Manual-Fragment für `foreign_*` (Trigger: „Zugriff auf ein anderes Projekt gewünscht") — kompakt, ein Hook, kein Capability-Dump im Prompt.

### S4 — Tests
Gewählt: **Mockito-Unit-Tests** für die sicherheitskritische Logik statt schwergewichtigem
Brain+Foot+Mongo-E2E (CLAUDE.md: Pures-Logik-First, qa nicht prophylaktisch ausweiten). Die
eigentliche Garantie liegt im geteilten `ForeignAccessSupport` — `ForeignAccessSupportTest`:
- `resolveForeign` reicht die verlangte `Action` als `Resource.Project`-Check an den
  `PermissionService` (READ **und** DELETE), lehnt blanke Namen / unbekannte / SYSTEM-Projekte
  **vor** dem Data-Zugriff ab, propagiert Permission-Denial.
- `resolveTarget` defaultet auf das aktuelle Projekt, ehrt expliziten `toProjectId`, lehnt
  SYSTEM (außer `_vance`) und fehlenden Scope ab.
- `reserved(...)` markiert nur `_`-Namespaces.
Ein E2E in `qa/ai-test/` bleibt optional/on-demand, wenn ein Bug ohne ihn nicht reproduzierbar ist.

### S5 — Doku / Referenz
- CLAUDE.md-Referenzliste um `specification/public/foreign-document-access.md` ergänzen (nach Implementierung).
- `readme/` Feature-Notiz (post-implementation).

## Reihenfolge
S1 → S2 → S3 → `./wb build vance` (Unit + qa-compile) → S4 (`./wb qa` it-Lane) → S5.
Ein Modul (`vance-brain`) betroffen, keine parallelen Umbauten. `vance-api` nur falls neue DTOs (Search-Result-Shape) nötig — bevorzugt bestehende `DocumentListing`/`DocumentMetaListing` wiederverwenden.
