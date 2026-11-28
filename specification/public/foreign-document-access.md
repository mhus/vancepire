# Foreign Document Access

> Projektübergreifender Dokumentzugriff innerhalb eines Tenants über eine dedizierte, read-zentrierte Tool-Familie `foreign_*`. Löst die bestehende `cross_doc_*`-Familie ab und vereint sie mit dem neuen Read-Pfad.

## 1. Motivation & Abgrenzung

Der Normalfall in Vancetope ist strikte Projekt-Isolation: `doc_*`-Tools arbeiten implizit im aktuellen Projekt des Think-Process, und die Scope-Kaskade sieht **nie seitlich** (`architektur-scopes-clients.md` — „zwischen Projekten ist nichts sichtbar, Austausch nur über die gemeinsame Elternebene"). Das ist eine Aussage über **automatische Memory-/Kontext-Sichtbarkeit**, nicht ein Zugriffsverbot.

Es gibt aber einen realen Bedarf für **expliziten, autorisierten On-Demand-Zugriff** über die Projektgrenze:

- „Schau mal in Projekt XY, da haben wir das so gelöst — das hätte ich hier auch gerne."
- „Kopier aus Projekt XY die Ergebnisse des Suchlaufs hierher."

`foreign_*` bedient genau das: es ist **kein** Memory-Bleed, sondern ein Werkzeug, das ein Modell bewusst greifen muss, gated durch die normale Permission-Kette. Die gemeinsame Elternebene zweier Projekte ist der Tenant — `foreign_*` bleibt konsequent **tenant-intern**.

Bisher konnte nur Eddie (als Hub-Agent mit „Spot"/`workingProjectId`) faktisch in fremde Projekte greifen. Mit `foreign_*` wird der Zugriff ein **engine-neutrales, permission-getriebenes** Feature — insbesondere Arthur soll fremde Projekte **lesen** können, ohne Schreibrechte dort zu erhalten.

## 2. Kern-Invariante

> **Ein Process darf jedes Projekt lesen, auf dem sein Subject READER ist — schreiben aber nur dorthin, wo es CREATE hat.**

Die „read-only für Arthur"-Zusage entsteht damit **nicht** aus der Tool-Auswahl, sondern aus der Permission: Arthur ist auf Fremdprojekten typischerweise nur READER, also scheitert jedes Schreiben ins Fremdprojekt fail-closed am fehlenden CREATE/DELETE. Das ist konsistent mit der Vancetope-Regel „Enforcement-Punkte sprechen nie Rollen" (kein `if(isAdmin())`, kein Engine-Role-Gate für Dokumente) — siehe `permission-system.md`.

## 3. Tool-Oberfläche

Alle Tools sind Server-Tools (`@Component` in `vance-brain`), `deferred` (per `tool_list` auffindbar), und werden pro Recipe über `allowedToolsAdd` freigeschaltet. `projectId`/`fromProjectId` sind **Pflicht** — das hebt die Familie bewusst von den impliziten `doc_*`-Tools ab.

| Tool | Zweck | Permission |
|---|---|---|
| `foreign_project_list(query?)` | Lesbare Projekte auflisten; optionaler `query` filtert auf Name/Title. Ohne `query` = alle lesbaren. | `ProjectService.listReadableBy` |
| `foreign_doc_list(projectId, folder?)` | Dokumente eines Fremdprojekts auflisten (optional unter `folder`). | `Project READ` |
| `foreign_doc_search(projectId, query)` | Metadaten-/Pfad-Suche (Title/Summary/Tags/Pfad) im Fremdprojekt. **Kein RAG/Vektor-Query.** | `Project READ` |
| `foreign_doc_read(projectId, path\|id)` | Inhalt eines Fremd-Dokuments lesen. | `Project READ` + `Document READ` |
| `foreign_doc_copy(fromProjectId, fromPath, toProjectId?, toPath?)` | Kopieren; `toProjectId` default = aktuelles Projekt, `toPath` default = `fromPath`. | `READ` auf Quelle + `CREATE` auf Ziel |
| `foreign_doc_move(fromProjectId, fromPath, toProjectId?, toPath?)` | Copy-then-trash. Für Orchestratoren (Eddie/Trillian), **nicht** in Arthurs Recipe. | `READ`+`DELETE` Quelle + `CREATE` Ziel |

### 3.1 Warum ein `foreign_doc_copy` statt zwei

Richtung ist Parametrik, kein zweites Tool. Der häufigste Fall („aus XY hierher") ist `foreign_doc_copy(fromProjectId=XY, fromPath=…)` mit weggelassenem `toProjectId`. Eddies alter Fall „aktuell → fremd" ist derselbe Aufruf mit gesetztem `toProjectId`. Das hält die Kommando-Zahl klein (erklärtes Ziel) und lässt die Read-only-Garantie sauber aus der Permission fallen.

### 3.2 Copy-Semantik

`foreign_doc_copy`/`foreign_doc_move` erzeugen eine **frische Kopie**: Content plus ausgewählte Meta, **kein** `lineageId`-Link über die Projektgrenze (Verhalten wie Kit-Apply). Das Ziel-Dokument ist im neuen Projekt unabhängig. Geschrieben wird als `WriteReason.USER` (Zielpfad ist caller-kontrolliert).

## 4. Sicherheits-Randbedingungen

- **Tenant-intern:** kein Cross-Tenant-Zugriff. Ziel/Quelle außerhalb des Tenants → Fehler (`CROSS_PROJECT_NOT_IN_TENANT`), analog zum bestehenden `DocLinkTool`.
- **Gefilterte Listen heißen nicht „existiert nicht":** `foreign_project_list`
  und das generische `project_list` liefern, was der Aufrufer lesen darf —
  nicht, was es gibt. Ein Agent, der aus dem Fehlen auf Nicht-Existenz
  schließt und das nach oben meldet, macht aus einem fehlenden Grant ein
  Phantom-Projekt (real passiert, siehe `trillian-engine.md` §9a-Umfeld).
  `project_list` sagt es deshalb im Ergebnis selbst
  (`filteredByPermissions` + `note`) und in seiner Description; Namen oder
  Gesamtzahlen verrät es dabei nicht.
- **System-Projekte gefiltert:** Projekte mit `_`-Präfix (`_vance`, `_tenant`, `_user_*`) tauchen in `foreign_project_list` **nicht** auf und sind als Ziel für copy/move abgelehnt (wie bei `cross_doc_copy` heute). `foreign_doc_list`/`_search` blenden `_vance/…`-Pfade aus, damit keine Config-/Manual-Dokumente projektübergreifend leaken.
- **Access-verweigert:** fehlendes READ am Zielprojekt → `CROSS_PROJECT_DENIED` (Tool-Fehlermeldung, kein Prozess-Abbruch).
- **Enforcement-Punkt:** Projekt-Auflösung + READ-Check zentral analog `EddieContext.resolveProject` (der `projectId`-Param ist caller-kontrollierbar, daher harter `PermissionService.enforce` pro Aufruf).

## 5. Engine-Zuordnung

- **Arthur:** Recipe erhält via `allowedToolsAdd` die Tools 1–5 (`foreign_project_list`, `foreign_doc_list/search/read`, `foreign_doc_copy`). `foreign_doc_move` **nicht**. Faktisch read-only auf Fremdprojekten durch Permission.
- **Eddie / Trillian:** erhalten zusätzlich `foreign_doc_move` (Schreib-/Verschiebe-Orchestrierung). Kein Engine-Role-Gate — die Freischaltung geschieht rein über das jeweilige Recipe.

## 6. Verhältnis zur bisherigen `cross_doc_*`-Familie

`cross_doc_list_projects`, `cross_doc_copy`, `cross_doc_move` werden in `foreign_*` überführt:

| alt | neu |
|---|---|
| `cross_doc_list_projects` | `foreign_project_list` |
| `cross_doc_copy` | `foreign_doc_copy` |
| `cross_doc_move` | `foreign_doc_move` |

Grund für den Namenswechsel: `foreign_*` sagt unmittelbar „ein *anderes* Projekt" und generalisiert über Objekt-Typen (`foreign_doc_*` + `foreign_project_*`), während `cross_doc_list_projects` schon heute schief ist (doc-Präfix, listet aber Projekte). Recipes und Manual-Hooks, die die alten Namen referenzieren, werden mitgezogen (siehe Umsetzungsplan `planning/archive/foreign-document-access.md`).

## 7. Bewusste Nicht-Ziele (v1)

- **Keine Cross-Project-RAG/Vektor-Suche** — `foreign_doc_search` ist Metadaten-/Pfad-Suche. Semantische Suche über Projektgrenzen bleibt der RAG-Non-Goal (`rag.md`).
- **Kein Knowledge-Graph über Projektgrenzen** — bleibt KG-Roadmap.
- **Keine Herkunfts-/Update-Verknüpfung** kopierter Dokumente (kein Lineage über Projekte). Ein späteres „aus Quelle aktualisieren" wäre eine v2-Erweiterung.
