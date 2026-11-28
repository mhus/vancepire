# Vancetope — Session Groups

> Pro-Nutzer-Gruppierung der Sessions eines Projekts — reine UI-Ordnung, analog zu Projekt-Gruppen. Keine fachliche Funktion: kein Scope-Level, keine Rechte, keine Kaskade, kein Einfluss auf Think-Processes, Memory oder Orchestrierung. Jeder Nutzer organisiert seine eigene Session-Liste; die Gruppierung ist eine per-User-View-Tatsache und hängt daher **nicht** am (evtl. geteilten) Session-Dokument, sondern die Gruppe hält die Mitglieder-Liste.
>
> Siehe auch: [architektur-scopes-clients](public/architektur-scopes-clients.md) | [multi-user-sessions](multi-user-sessions.md) | [web-ui](public/web-ui.md)

---

## 1. Zweck

Sessions eines Projekts wachsen mit der Zeit zu einer flachen Liste, sortiert nur nach `pinned` + `lastActivityAt` (plus Text-Filter und Tags). Session-Groups geben dem Nutzer eine grobe visuelle Klammer darüber — wie **Projekt-Gruppen** Projekte im Scope-Tree bündeln.

Session-Groups sind **kein neuer Scope-Level**. Der Scope-Baum (Tenant → Projekt-Gruppe → Projekt → Session → Think-Process, siehe [architektur-scopes-clients](public/architektur-scopes-clients.md)) bleibt unberührt. Sie sind eine Sicht-Ebene zwischen Projekt und Session-Liste und existieren ausschließlich zur UI-Organisation.

## 2. Scope — pro Nutzer, pro Projekt

Session-Groups sind auf `(tenantId, projectId, userId)` skopiert. Konsequenzen:

- Jeder Nutzer sieht und verwaltet **nur seine eigenen** Gruppen.
- Die gleiche geteilte Session (`SessionDocument.allowMultipleClients`, siehe [multi-user-sessions](multi-user-sessions.md)) kann in den Gruppen verschiedener Nutzer unterschiedlich einsortiert sein — ohne Konflikt.

Kontrast zu Projekt-Gruppen (`ProjectGroupDocument`): die sind **tenant-weit geteilt** (`(tenantId, name)`) und über `ProjectDocument.projectGroupId` referenziert.

## 3. Warum die Referenz umgedreht ist

Der naheliegende Weg — ein Feld `sessionGroupId` auf dem `SessionDocument`, analog `ProjectDocument.projectGroupId` — trägt hier **nicht**. Der Projekt-Gruppen-Pattern funktioniert nur, weil ein Projekt genau einer tenant-weit geteilten Gruppe angehört.

Bei per-User-Gruppen + geteilten Sessions bricht das: eine geteilte Session könnte gleichzeitig in User A's Gruppe „Recherche" und User B's Gruppe „Kundenprojekt X" liegen. Ein einzelnes `sessionGroupId`-Feld auf dem geteilten Dokument kann nur **eine** Zuordnung tragen — B's private Sicht würde A's überschreiben.

**Entscheidung:** Die Gruppe (per-User) besitzt die Zuordnung. Das `SessionDocument` bleibt unangetastet; jede Gruppe hält die Liste ihrer Mitglieds-`sessionId`s.

## 4. Datenmodell — `SessionGroupDocument`

In `vance-shared`, Package `de.mhus.vance.shared.sessiongroup`, Collection `session_groups`:

```java
@Document(collection = "session_groups")
// Unique-Index: (tenantId, projectId, userId, name)
public class SessionGroupDocument {
    @Id String id;              // Mongo ObjectId, nur Persistenz
    String tenantId;            // → TenantDocument.name
    String projectId;           // → ProjectDocument.name
    String userId;              // Owner der Gruppe
    String name;                // fachlicher Key im (tenant,project,user)-Scope
    @Nullable String title;     // Display-Name
    int sortIndex;              // manuelle Gruppen-Reihenfolge
    List<String> sessionIds;    // Mitglieder (→ SessionDocument.sessionId), reine Mengen-Zugehörigkeit
    @Nullable Instant createdAt;
}
```

- `name` folgt der Identifier-Konvention (`^[a-z0-9][a-z0-9_-]*$`), ist der fachliche Schlüssel und **immutabel**.
- `title` ist der Display-Name (nicht eindeutig).
- Bewusst **weggelassen** ggü. `ProjectGroupDocument`: kein `enabled`, kein reservierter `archived`-Sondername. Archivierte Sessions regelt der bestehende `SessionStatus.ARCHIVED` + `includeArchived`-Filter, nicht eine Gruppe.

### 4.1 `sessionIds` ist Mengen-Zugehörigkeit, keine Reihenfolge

Die Listen-Reihenfolge ist **nicht signifikant**. Sessions rendern innerhalb einer Gruppe weiter in der Server-Sortierung (`pinned + lastActivityAt`). Nur die Gruppen untereinander ordnen manuell über `sortIndex`. Manuelles Per-Session-Ordering gibt es bewusst nicht (kein Pflegeaufwand bei neuen Nachrichten).

### 4.2 Invarianten

- **Eine Session in höchstens einer Gruppe pro Nutzer.** Beim Zuweisen entfernt der Service die `sessionId` aus allen anderen Gruppen desselben `(tenant, project, user)`. „Ohne Gruppe" = in keiner Gruppe gelistet (kein Sentinel-Dokument).
- **Referenzen sind weich.** `sessionIds` sind kein harter FK. Beim Rendern werden IDs ignoriert, die nicht (mehr) in der geladenen, für den Nutzer sichtbaren Session-Liste auflösen (gelöscht / archiviert-und-ausgefiltert / nicht mehr geteilt). Kein Cleanup-Kaskade beim Session-Delete nötig.

## 5. Service — `SessionGroupService`

In `vance-shared`, hält die Datenhoheit über `SessionGroupDocument`. Kein anderer Service greift direkt auf die Collection oder das (package-private) `SessionGroupRepository` zu.

| Methode | Verhalten |
|---|---|
| `list(tenant, project, user)` | Alle Gruppen, sortiert nach `sortIndex`. |
| `create(tenant, project, user, name, title)` | Neue Gruppe, `sortIndex = max+1`. `SessionGroupAlreadyExistsException` bei Namenskollision. |
| `rename(tenant, project, user, name, title)` | Nur `title` mutabel. `SessionGroupNotFoundException` wenn fehlend. |
| `delete(tenant, project, user, name)` | Löscht die Gruppe; Mitglieds-Sessions werden dadurch ungrouped (nicht gelöscht). |
| `reorder(tenant, project, user, orderedNames)` | Setzt `sortIndex` aus der Listen-Position; unbekannte Namen ignoriert. |
| `assign(tenant, project, user, sessionId, groupName)` | Verschiebt in `groupName`; `null` = ungroup. |
| `unassign(tenant, project, user, sessionId)` | Aus allen Gruppen entfernen. |

**Atomare Listen-Ops:** `assign`/`unassign` laufen über `MongoTemplate` — `$pull` der `sessionId` aus allen Gruppen im Scope (`updateMulti`), dann `$addToSet` in die Ziel-Gruppe (`updateFirst`). Ein Move berührt so zwei Dokumente sequenziell, jeweils atomar; als seltene Einzelnutzer-Aktion ohne Contention unkritisch.

## 6. REST-API

**Nutzerseitig, nicht `/admin`** (im Gegensatz zu Projekt-Gruppen). Controller `SessionGroupController` in `vance-brain` unter `/brain/{tenant}/session-groups`. `userId` kommt aus dem authentifizierten Request; `projectId` per Query-Param bzw. Body. Projekt-Level-Access wird pro Operation enforced (`Resource.Project` + `READ`/`CREATE`/`WRITE`/`DELETE`).

| Verb + Pfad | Body | Ergebnis |
|---|---|---|
| `GET  …/session-groups?projectId=` | — | `List<SessionGroupDto>` |
| `POST …/session-groups` | `SessionGroupCreateRequest {projectId, name, title}` | `201` + `SessionGroupDto` |
| `PUT  …/session-groups/{name}?projectId=` | `SessionGroupRenameRequest {title}` | `SessionGroupDto` |
| `DELETE …/session-groups/{name}?projectId=` | — | `204` |
| `PUT  …/session-groups/order?projectId=` | `SessionGroupReorderRequest {orderedNames[]}` | reordered `List<SessionGroupDto>` |
| `PUT  …/session-groups/assign?projectId=` | `SessionGroupAssignRequest {sessionId, groupName?}` | `204` |

`assign` mit fehlendem/`null` `groupName` = ungroup (ein Endpoint für zuweisen/verschieben/entfernen). DTOs liegen in `vance-api` Package `de.mhus.vance.api.session`, `@GenerateTypeScript("session")`; `SessionSummaryRichDto` bleibt **unverändert** — die Gruppen-Zugehörigkeit lebt nicht auf der Session.

## 7. Frontend

Shared REST-Layer `@vance/shared` `rest/session-groups.ts`; Composable `useSessionGroups` (`vance-face`, `projectId` pro Aufruf) kapselt list/create/rename/delete/reorder/assign. Kein direkter REST-Code in Komponenten.

### 7.1 settings.html — Verwaltung

Die Session-Groups-Karte erscheint auf der Settings-Page im Tab „Projekt“, sobald ein **Projekt**-Scope gewählt ist (die Sidebar-Auswahl liefert das Projekt — kein separater Selector). Anlegen (Name wird slugifiziert, Original wandert in `title` wenn leer), Inline-Rename, Delete mit Bestätigung, Session-Count pro Gruppe. i18n unter `scopes.sessionGroups.*`.

### 7.2 /chat — voller Umfang (`PickerView.vue`)

- **Gruppierte Anzeige:** „Ohne Gruppe" führt, benannte Gruppen folgen nach `sortIndex`. Sessions innerhalb behalten die Server-Sortierung.
- **Session verschieben — primär Drag & Drop:** Session-Cards sind draggable (MIME `application/x-vance-session`), Gruppen-Blöcke inkl. „Ohne Gruppe" sind Drop-Zonen mit Highlight + Auto-Scroll → `assign`.
- **Gruppe anlegen** über „+ Gruppe"-Modal (Slugify wie scopes).
- **Gruppen-Reihenfolge** über ▲/▼-Buttons pro Header → `reorder`.
- **Delete** pro Gruppe (mit Bestätigung), **Collapse** pro Block.
- i18n unter `chat.picker.groups.*`.

### 7.3 /cortex — read-only (`SessionPickerPanel.vue`)

Gleiche gruppierte Darstellung wie chat, aber **ohne** Drag / Create / Reorder / Delete. Nur sticky Gruppen-Header mit Collapse-Toggle + Session-Count + Liste. Klick auf eine Session öffnet sie im Cortex-Tab.

### 7.4 Live-Updates & Persistenz

Keine Live-WS-Sync (konsistent mit „Live-Updates nur im Chat-Editor", siehe [web-ui](public/web-ui.md) §3–§4). Gruppen-Änderungen werden per REST-Reload sichtbar.

**Collapse-State** wird per-User/per-Projekt persistiert — analog zur Projekt-Sidebar (`ProjectListSidebar`). Endpoint `GET`/`PUT /brain/{tenant}/me/ui-state/session-groups` (`SessionGroupsUiStateDto {collapsedKeys}`), Storage-Key `webui.sessionGroups.collapsed` auf dem `_user_<login>`-Projekt. Keys sind client-namespaced als `<projectId>::<key>`, damit gleichnamige Gruppen verschiedener Projekte nicht denselben State teilen. Bewusst **getrennt** vom Projekt-Sidebar-`SidebarUiStateDto`, damit die beiden unabhängigen Komponenten sich nicht gegenseitig überschreiben. Chat- und Cortex-Picker teilen sich den State (Composable `useSessionGroupCollapse`, debounced Save).

## 8. Was Session-Groups nicht sind

- **Kein Scope, keine Rechte, keine Kaskade** — keine Auswirkung auf Think-Processes, Memory, Suspend, Orchestrierung.
- **Keine Reihenfolge innerhalb der Gruppe** — Sessions bleiben auto-sortiert.
- **Keine Regel-basierte Zuordnung** (z.B. „nach Tag gruppieren") — rein manuell.
- **Nicht geteilt** — anders als Projekt-Gruppen sieht jeder Nutzer nur seine eigenen.
