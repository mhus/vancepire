# Session Groups — Per-User-Gruppierung von Sessions

> ⚠ **Überholt — Implementierungs-Plan, nicht mehr Wahrheit.**
> Session Groups sind seit 2026-07-02 produktiv. Die normative Spec ist
> `specification/session-groups.md`.
> Dieses Planning-Dokument bleibt als historischer Pfad erhalten
> (Referenz-Umkehr-Rationale, Variante-A-Entscheidung, umgesetzte
> Abweichungen in den §7-Blöcken).

Status (historisch): **Draft.** Bestätigte Entscheidungen sind markiert;
umgesetzte Abweichungen in §7.

---

## 1. Warum

Sessions eines Projekts wachsen mit der Zeit zu einer flachen Liste, die nur
über `pinned` + `lastActivityAt` sortiert ist (plus Text-Filter und Tags).
Für Nutzer mit vielen parallelen Themen fehlt eine grobe visuelle Klammer —
analog zu den **Project-Groups**, die Projekte im Scope-Tree bündeln.

Session-Groups sind eine **reine UI-Gruppierung**. Sie haben **keine**
fachliche Funktion: keine Rechte, keine Kaskade, keine Auswirkung auf
Think-Processes, Memory oder Orchestrierung. Der Scope-Baum (Tenant →
Projekt-Gruppe → Projekt → Session → Think-Process) bleibt unberührt.
Session-Groups sind kein neuer Scope-Level, sondern eine Sicht-Ebene
zwischen Projekt und Session-Liste.

Ziel-UIs:

- **chat.html** — Gruppen anlegen, Sessions per Drag & Drop in eine Gruppe
  verschieben (Fallback: Move-Menü pro Session, §7.2), Gruppen-Reihenfolge
  ändern.
- **cortex.html** — nur gruppierte Anzeige (read-only) im Session-Picker.
- **scopes.html** — Gruppen anlegen / umbenennen / löschen (Admin-Sicht,
  mit vorgeschaltetem Projekt-Selector, da scopes tenant-weit ist).

## 2. Kern-Entscheidung — die Referenz dreht sich um

Der naheliegende Weg wäre, den Project-Group-Pattern zu spiegeln: ein Feld
`sessionGroupId` auf dem `SessionDocument`, das auf `SessionGroupDocument.name`
zeigt (analog `ProjectDocument.projectGroupId → ProjectGroupDocument.name`).

**Das funktioniert hier nicht.** Der Project-Group-Pattern trägt nur, weil
ein Projekt genau einer **tenant-weit geteilten** Gruppe angehört. Session-
Groups sind dagegen **pro Nutzer** (siehe §3), und Sessions können **geteilt**
sein (`SessionDocument.allowMultipleClients`, siehe
`specification/multi-user-sessions.md`).

Konflikt: Eine geteilte Session könnte gleichzeitig in User A's Gruppe
„Recherche" und User B's Gruppe „Kundenprojekt X" liegen. Ein einzelnes
`sessionGroupId`-Feld auf dem geteilten Dokument kann nur **eine** Zuordnung
tragen — B's private Sicht würde A's überschreiben. Die Gruppierung ist eine
**per-User-View-Tatsache** und darf physisch nicht am geteilten Session-
Dokument hängen.

**Entscheidung:** Die Gruppe (per-User) besitzt die Zuordnung, nicht die
Session. Das `SessionDocument` bleibt **unangetastet**.

## 3. Scope — per Nutzer + pro Projekt

**Bestätigt:** Session-Groups sind pro `(tenantId, projectId, userId)`. Jeder
Nutzer organisiert seine eigene Session-Liste; die gleiche geteilte Session
kann in Group-Docs verschiedener User unterschiedlich einsortiert sein — ohne
Konflikt, weil jede Group einem User gehört.

Kontrast zu Project-Groups: die sind tenant-weit geteilt (`(tenantId, name)`).

## 4. Datenmodell — `SessionGroupDocument` mit Mitglieder-Liste

**Bestätigt: Variante A** (Mitglieder-Liste auf der Gruppe) statt einer
separaten Zuordnungs-Collection. Grund: matcht exakt, wie die UI rendern will
(„lade meine Gruppen für dieses Projekt, jede hat ihre Session-IDs in
Reihenfolge"), hält das geteilte `SessionDocument` sauber, und liefert
Gruppen- **und** Session-Reihenfolge natürlich mit.

Neues Package `de.mhus.vance.shared.sessiongroup` (in `vance-shared`), mit
`package-info.java` + `@NullMarked` (Konvention).

```java
@Document(collection = "session_groups")
// Unique-Index: (tenantId, projectId, userId, name)
public class SessionGroupDocument {
    @Id
    private @Nullable String id;         // Mongo ObjectId, nur Persistenz

    private String tenantId;
    private String projectId;            // verweist auf ProjectDocument.name
    private String userId;               // Owner der Gruppe

    private String name;                 // fachlicher Key im (tenant,project,user)-Scope
    private @Nullable String title;      // Display-Name
    private int sortIndex;               // manuelle Gruppen-Reihenfolge

    private List<String> sessionIds;     // meine Sessions in dieser Gruppe (Mengen-Zugehörigkeit,
                                         // keine Reihenfolge — siehe §9.1; verweist auf SessionDocument.sessionId)
    private @Nullable Instant createdAt;
}
```

Bewusst **weggelassen** ggü. `ProjectGroupDocument`:

- Kein `enabled` und kein reservierter `archived`-Sondername — Sessions
  haben dafür bereits `SessionStatus.ARCHIVED`. Archivierte Sessions werden
  über den bestehenden `includeArchived`-Filter geregelt, nicht über eine
  Gruppe.

### 4.1 Invarianten (im Service erzwungen)

- **Eine Session in max. einer meiner Gruppen.** Beim Zuweisen einer Session
  zu Gruppe G entfernt der Service dieselbe `sessionId` aus allen anderen
  Group-Docs desselben `(tenant, project, user)`. „Ungrouped" = in keiner
  Gruppe gelistet (kein Sentinel-Doc).
- **Referenzen sind weich.** `sessionIds` sind kein harter FK. Beim Rendern
  werden IDs rausgefiltert, die nicht (mehr) in der geladenen, für den User
  sichtbaren Session-Liste auflösen (gelöscht / archiviert-und-ausgefiltert /
  nicht mehr geteilt). Keine Cleanup-Kaskade beim Session-Delete nötig — der
  Filter fängt Dangling-IDs beim Lesen ab. (Optionaler Lazy-Prune: beim
  nächsten Group-Write tote IDs mit ausschreiben.)

## 5. Backend — `SessionGroupService` (Datenhoheit)

Neuer Service in `vance-shared`, hält die Datenhoheit über
`SessionGroupDocument`. Kein anderer Service greift direkt auf die
`session_groups`-Collection oder das Repository zu.

Methoden (alle mit `tenantId, projectId, userId` als Scope-Klammer):

```java
List<SessionGroupDocument> list(tenant, project, user);           // sortiert nach sortIndex
SessionGroupDocument create(tenant, project, user, name, title);  // sortIndex = max+1
SessionGroupDocument rename(tenant, project, user, name, title);  // nur title mutabel
void delete(tenant, project, user, name);                         // Sessions werden ungrouped, nicht gelöscht
void reorderGroups(tenant, project, user, orderedNames);          // setzt sortIndex neu
void assign(tenant, project, user, sessionId, groupName);         // aus anderen Gruppen entfernen + hinzufügen
void unassign(tenant, project, user, sessionId);                  // aus allen Gruppen entfernen
```

- `name` ist immutabel (fachlicher Key), nur `title` und Gruppen-Reihenfolge
  (`sortIndex`) ändern sich — analog `ProjectGroupService.update`.
- `assign` fügt die `sessionId` in die Ziel-Gruppe ein (kein `index`: die
  Reihenfolge **innerhalb** der Gruppe ist auto-sortiert, §9.1). Move zwischen
  zwei Gruppen berührt zwei Docs: pull aus alter, push in neue — im Service
  sequenziell, jeweils atomar via `MongoTemplate.updateFirst` / `findAndModify`
  (`$pull` / `$addToSet`). Seltene Einzelnutzer-Aktion, keine Contention.
- **Metriken** (Micrometer, Konvention `vance.<bereich>.<thing>`):
  `vance.sessiongroup.creates`, `vance.sessiongroup.assigns` mit `outcome`-Tag
  wo sinnvoll. Keine Tenant/Project/User-IDs als Tag.

Exceptions analog `projectgroup`: `SessionGroupAlreadyExistsException`,
`SessionGroupNotFoundException` (typisiert, kein generisches Werfen).

## 6. REST-API — nutzerseitig, nicht `/admin`

**Wichtig:** Project-Groups liegen unter `/brain/{tenant}/admin/...`.
Session-Groups sind end-user-facing (chat.html-Nutzer legt selbst an) →
**nicht** unter `/admin`. Neuer Controller im `vance-brain`
`session`-Package (`SessionGroupController`), analog Aufbau zu
`SessionListController`. `userId` kommt aus dem authentifizierten Request
(wie bei `SessionListController.list`), nicht als Parameter.

```
GET    /brain/{tenant}/session-groups?projectId=…            → List<SessionGroupDto>
POST   /brain/{tenant}/session-groups                        → create {projectId, name, title}
PUT    /brain/{tenant}/session-groups/{name}?projectId=…     → rename {title}
DELETE /brain/{tenant}/session-groups/{name}?projectId=…     → delete
PUT    /brain/{tenant}/session-groups/order?projectId=…      → reorderGroups {orderedNames[]}
PUT    /brain/{tenant}/session-groups/assign?projectId=…     → assign {sessionId, groupName|null, index?}
```

`assign` mit `groupName=null` = unassign (ungrouped). Ein Endpoint für
zuweisen/verschieben/entfernen hält den Drag-Drop-Client-Code einfach.

Neue DTOs in `vance-api` (Package `de.mhus.vance.api.session` oder eigenes
`sessiongroup`), `@GenerateTypeScript`-annotiert für die TS-Generierung:

- `SessionGroupDto` — `{ name, title, sortIndex, sessionIds }`
- `SessionGroupCreateRequest` — `{ projectId, name, title }`
- `SessionGroupRenameRequest` — `{ title }`
- `SessionGroupReorderRequest` — `{ orderedNames: List<String> }`
- `SessionGroupAssignRequest` — `{ sessionId, groupName (nullable) }`

`SessionSummaryRichDto` bleibt **unverändert** — die Gruppen-Zugehörigkeit
lebt nicht auf der Session, sondern in den Group-Docs. Der Client joint
clientseitig (Session-Liste × Group-Docs) beim Rendern.

## 7. Frontend

### 7.1 Shared REST-Layer

Neue Datei `packages/shared/src/rest/session-groups.ts` (analog
`sessions.ts`): `listSessionGroups`, `createSessionGroup`, `renameSessionGroup`,
`deleteSessionGroup`, `reorderSessionGroups`, `assignSession`. Alles über den
`@vance/shared`-fetch-Wrapper, kein direkter REST-Code in Vue-Komponenten.

> **Umgesetzt (2026-07-02).** Realisiert in `PickerView.vue`: gruppierte
> Blöcke (Card-Markup einmalig, `sessionBlocks`-Computed joint Sessions gegen
> `group.sessionIds`), Drag&Drop von Sessions in Gruppen/„Ohne Gruppe"
> (inkl. Auto-Scroll, MIME `application/x-vance-session`), „+ Gruppe"-Modal mit
> Slugify, Delete pro Gruppe, Collapse pro Block. Abweichungen vom Entwurf
> unten: **Gruppen-Reorder via ▲/▼-Buttons** statt Drag (robuster, kein
> Dual-Mode-Drag); **Collapse lokal (in-memory)** statt `me/ui-state`-persistiert
> (kein Backend-Feld dafür angelegt); **Move-Menü-Fallback noch nicht gebaut** —
> erst wenn D&D sich als unzureichend erweist. Sessions innerhalb einer Gruppe
> behalten die Server-Sortierung (`pinned + lastActivityAt`). i18n unter
> `chat.picker.groups.*`.

### 7.2 chat.html — `PickerView.vue` (voller Umfang)

- Beim Laden zusätzlich zu `listSessions()` die `listSessionGroups(projectId)`
  ziehen. Rendern: pro Gruppe (nach `sortIndex`) ein Header mit
  Collapse-Toggle, darunter die Sessions in `sessionIds`-Reihenfolge; am Ende
  ein „Ungrouped"-Block für Sessions, die in keiner Gruppe stehen.
- **Innerhalb** einer Gruppe: Sessions werden weiter automatisch nach
  `pinned + lastActivityAt` sortiert (§9.1) — die `sessionIds`-Liste ist reine
  Mengen-Zugehörigkeit, ihre Reihenfolge wird beim Rendern ignoriert. Über
  Gruppen hinweg ordnet `sortIndex`.
- **Gruppe anlegen**: kleines Inline-Formular / Modal (`VModal` + `VInput`)
  → `createSessionGroup`.
- **Session verschieben — primär Drag & Drop**: Session-Card draggable,
  Gruppen-Header/-Body als Drop-Zone. Mechanik ist in
  `components/ProjectListSidebar.vue` (Z. 467–637) bereits fertig
  implementiert (native `DataTransfer`, vendored MIME-Type, Auto-Scroll) — als
  Blueprint adaptieren mit eigenem MIME `application/x-vance-session`. Drop →
  `assignSession`.
- **Fallback — Move-Menü**: falls Drag & Drop sich hier nicht gut anfühlt
  (z.B. Touch, lange Listen), stattdessen pro Session-Card ein kleiner Button
  (Icon, z.B. Ordner/⋯), der ein Dropdown/`VModal` mit den Projekt-Gruppen +
  „Ohne Gruppe" öffnet → `assignSession` (`groupName` bzw. `null`). Beide
  Wege rufen denselben Endpoint; die Entscheidung fällt beim Ausprobieren, das
  Backend ist davon unberührt.
- **Gruppen-Reorder**: Gruppen-Header draggable → `reorderSessionGroups`
  (bzw. Hoch/Runter-Buttons, wenn auf den Menü-Fallback umgeschwenkt wird).
- **Collapse-State** pro Gruppe: analog `ProjectListSidebar` (Z. 238–334) in
  `me/ui-state` persistieren (eigener Key, z.B. `session-groups`).

### 7.3 cortex.html — `SessionPickerPanel.vue` (read-only)

Gleiche gruppierte Darstellung wie 7.2, aber **ohne** Drag-Drop und ohne
Anlegen/Umbenennen. Nur Gruppen-Header + Collapse + Session-Liste. Lädt
dieselben Group-Docs.

> **Umgesetzt (2026-07-02).** `sessionBlocks`-Computed identisch zu chat
> (ungrouped-first), sticky Gruppen-Header mit Collapse-Toggle + Count,
> read-only. Kein Drag, kein Create/Reorder/Delete. Collapse lokal
> (in-memory). Wiederverwendet `chat.picker.groups.ungrouped` für das Label.

### 7.4 scopes.html — `ScopesApp.vue` (Admin-CRUD)

- Neues Composable `composables/useSessionGroups.ts` (kein `admin`-Prefix,
  Endpoints aus §6, projectId pro Aufruf). Anlehnung an `useAdminProjectGroups.ts`.
- **Umgesetzt (2026-07-02):** kein separater Projekt-Selector nötig — scopes
  hat über den Sidebar-Tree bereits eine Projekt-Auswahl. Die Session-Groups-
  Karte erscheint im Main-Pane, sobald ein **Projekt** selektiert ist (neben
  Languages/Kit), mit Create / inline-Rename / Delete + Session-Count pro
  Gruppe. Kein Drag-Drop hier — nur Gruppen-Verwaltung. i18n unter
  `scopes.sessionGroups.*` (de/en).

## 8. Was Session-Groups NICHT tun (Abgrenzung)

- Kein Scope, keine Rechte, keine Memory-/Suspend-Kaskade.
- Keine Live-WS-Sync (v1). Gruppen-Änderungen werden wie andere Picker-Daten
  per REST-Reload sichtbar (konsistent mit „Live-Updates nur im Chat-Editor",
  `specification/public/web-ui.md` §3-§4).
- Keine automatische Regel-basierte Zuordnung (z.B. „nach Tag gruppieren") —
  rein manuell.

## 9. Offene Punkte

1. **Session-Reihenfolge innerhalb einer Gruppe.** *Entschieden: automatisch.*
   Gruppen ordnet der Nutzer manuell via `sortIndex`; Sessions **innerhalb**
   einer Gruppe bleiben nach `pinned + lastActivityAt` auto-sortiert (kein
   Konflikt, keine Pflege bei neuen Nachrichten). `sessionIds` ist damit reine
   Mengen-Zugehörigkeit — die Listenreihenfolge wird beim Rendern ignoriert,
   und `assign` braucht keinen `index`.
2. **Delete-Verhalten der Gruppe.** Bestätigt: Sessions werden ungrouped
   (nicht gelöscht). Rückfrage-Dialog im UI vor Delete (analog Project-Group).
3. **Spec-Datei.** Nach der Implementierung eine normative Spec unter
   `specification/` anlegen (analog `document-lock.md`) und dieses Planning-
   Dokument als „überholt" markieren. Verweise in `CLAUDE.md` (Referenz-Liste)
   ergänzen.

## 10. Umsetzungs-Reihenfolge (Schritt für Schritt, ein Modul nach dem anderen)

1. **vance-api**: DTOs + `@GenerateTypeScript` (§6). Allein kompilierbar.
2. **vance-shared**: `sessiongroup`-Package (`package-info.java`,
   `SessionGroupDocument`, Repository, `SessionGroupService`, Exceptions),
   Unit-Tests für Service (assign/move/reorder/invarianten,
   Failure-Pfade) — JUnit 5 + Mockito + AssertJ.
3. **vance-brain**: `SessionGroupController` (§6).
4. **client (shared)**: `rest/session-groups.ts` + `index`-Export.
5. **client (vance-face)**: scopes.html (Composable + CRUD) → cortex.html
   (read-only Anzeige) → chat.html (voller Drag-Drop + Anlegen + Reorder).
6. TS-Typen via `wb build face` frisch generieren, `wb build` grün halten.

Ein Schritt = ein abgeschlossenes Modul; keine parallelen Umbauten über
mehrere Module gleichzeitig.
