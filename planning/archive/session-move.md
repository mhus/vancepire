# Session Move — Session in ein anderes Projekt verschieben

Status: **Umgesetzt** (2026-08-05).

Gebaut: shared-Datenhoheits-Methoden (`SessionService.setProjectId`,
`ThinkProcessService.retargetProject`, `MemoryService.deleteBySession`,
`SessionGroupService.removeSessionFromProject`), `SessionMoveService` (Guard +
Orchestrierung) in vance-brain, Endpoint `POST /brain/{tenant}/sessions/{sessionId}/move`
(+ DTOs `SessionMoveRequest`/`SessionMoveResponse`, Exceptions → 404/400/409), Web-UI
(`moveSession`-REST, `move`-Action, Menüpunkt „In Projekt verschieben…" +
`SessionMoveDialog.vue` mit Pflicht-Warnung, i18n de/en). §8 (Delete-Kaskaden-Aufräumen)
mitgezogen: `SessionLifecycleService.deleteSession` räumt jetzt ebenfalls session-scoped
Memories + Group-Membership. Tests: Unit (shared + Move-Service + Delete-Cleanup, grün) +
`SessionMoveE2ETest` (`qa/ai-test`, `@Tag("it")`, 4/4 grün).

Ein **In-Place-Move** einer Session in ein anderes Projekt desselben Tenants, ausgelöst
aus dem Session-Menü in `chat.html` (neben `Duplicate`). Die `sessionId` bleibt erhalten;
`projectId` wird über alle Session-scoped Collections umgeschrieben. Bewusst **kein** Kopieren
(dafür gibt es `session-exchange.md`) und bewusst **verlustbehaftet** beim projekt-gebundenen
Gedächtnis — die Folgen sind akzeptiert und werden dem Nutzer vor dem Move als Warnung +
Confirmation gezeigt.

## 1. Abgrenzung zu `session-exchange.md`

| | Session Exchange (existiert) | Session Move (dieser Plan) |
|---|---|---|
| Mechanik | Export → Datei → Import | In-Place-Update in Mongo |
| `sessionId` | **neu** beim Import | **bleibt** |
| Surface | anus-Commands (+ Brain-Export-Endpoint) | Web-UI-Menüpunkt + Brain-Endpoint |
| Tenant | auch cross-tenant | **nur same-tenant** (v1) |
| Zweck | Sichern, fremde Transkripte anknüpfen | Session organisatorisch umhängen |

Cross-Tenant-Umzug bleibt der Export/Import-Weg. Move ist same-tenant, weil `projectId`
im Tenant-Scope aufgelöst wird und ein Tenant-Wechsel zusätzlich `tenantId` über RAG-Index,
Permission-Grants und Pod-Affinität ziehen würde — das ist explizit **nicht** v1.

## 2. Ausgangslage (verifiziert)

`projectId` ist über mehrere Collections **denormalisiert** verteilt (nicht nur am
Session-Doc). Der Move muss jede Stelle bewusst behandeln:

| Collection | sessionId | projectId | Move-Aktion |
|---|---|---|---|
| `sessions` | — (self) | `SessionDocument:92` | **umschreiben** |
| `think_processes` | `:72` | `:69` (denorm. bei Spawn) + `workingProjectId:325` | **umschreiben** (alle Prozesse der Session) |
| `chat_messages` | `:160` | — (kein projectId) | nichts |
| `memories` | `:70` (nullable) | `:67` ("always set") | **nicht migrieren** → aufräumen (§4) |
| `session_groups` | `sessionIds`-Liste `:58` | `:47` (Teil Unique-Key) | Membership im Quellprojekt entfernen |
| `inbox_items` | `originSessionId:64` | — | nichts (historisch) |
| `llm_traces`/`llm_usage`/`event_log` | ja | ja (denorm.) | nichts (historische Telemetrie, stale ok) |

Weitere verifizierte Fakten:

- **Pod-Affinität liegt am Projekt, nicht an der Session** (`SessionDocument:34-37`,
  `ProjectDocument.homeNode:75`). Zielprojekt = potenziell anderer Home-Pod. Deshalb Move nur
  bei nicht-laufender Session (§3). `SessionService.unbindAllForProjects` (`:592`) existiert
  bereits als Unbind-Baustein.
- **`ThinkProcessDocument`** hat Unique-Index `{tenant, sessionId, name}` (`:43-46`) — der bleibt
  beim Move gültig (sessionId unverändert), muss also nicht angefasst werden.
- **`ThinkEngineContext.projectId`** wird aus `process.getProjectId()` mit Fallback
  `session.getProjectId()` aufgelöst (`ThinkEngineService:158-166`). Beide Quellen zeigen nach
  dem Move aufs Zielprojekt → konsistent, sobald beide Collections umgeschrieben sind.
- **RAG/Memory-Kaskade** filtert `tenant→project→session→process` und der Default-RAG ist
  projekt-gebunden (`findDefaultRag(tenant, projectId)`, z.B. `MemorySearchTool:99-100`).
  Nach dem Move zeigt die Session auf den RAG des Zielprojekts — das im alten Projekt
  akkumulierte Gedächtnis reist **nicht** mit (bewusste v1-Grenze).
- **Kein Move-Code existiert.** `SessionService` liest `projectId` nur (`findByTenantIdAndProjectId:222`),
  schreibt es nie um. Kein `moveSession`/`changeProject`/`/move`-Endpoint irgendwo.
- **Delete-Kaskade** (`SessionLifecycleService.deleteSession:301-323`) löscht `chat_messages` +
  `think_processes` + Session-Doc, **aber keine Memories** und **keine Session-Groups**. Das ist
  eine bekannte Lücke; der Move-Plan zieht das Aufräumen für seinen Pfad sauber (§4) und wir
  können die Delete-Kaskade optional gleich mit nachziehen (§8).

## 3. Entscheidungen (fix)

- **Nur nicht-laufende Sessions.** Erlaubt: Session-Status ∈ {IDLE, SUSPENDED, CLOSED} **und**
  kein Think-Process der Session in {RUNNING}. Sonst 409 mit klarer Message. Umgeht das
  verteilte Lifecycle-/Pod-Migrationsproblem komplett. Aktive WS-Bindung wird vor dem Move
  gelöst (Unbind), damit kein Client auf eine „umziehende" Session schreibt.
- **Memory wird nicht migriert.** Session-/Process-scoped `MemoryDocuments` reisen **nicht** mit.
  Da sie im Quellprojekt nach dem Move verwaist wären (keine Session dort referenziert sie mehr),
  wird das flüchtige **Arbeitsgedächtnis** (ARCHIVED_CHAT/SCRATCHPAD/PLAN/…) im Rahmen des Move
  **gelöscht** — projekt-/tenant-scoped Memories (keine `sessionId`) bleiben unberührt. **Ausnahme:
  `MemoryKind.INSIGHT`** (Knowledge-Graph-Promotions via `PrakPromotionService`) wird **verschont**:
  sie sind projekt-durabel und können von Relations referenziert werden — sie zu löschen würde
  Wissen verlieren und Referenzen ins Leere zeigen lassen. `MemoryService.deleteBySession` filtert
  daher `kind != INSIGHT` (`deleteByTenantIdAndSessionIdAndKindNot`). Das ist das „soweit sinnvoll
  aufräumen".
- **Same-tenant only.** `projectId`-Wechsel innerhalb desselben `tenantId`. Cross-tenant → Export/Import.
- **Alle Think-Processes der Session ziehen mit.** Nicht nur der `chatProcessId`-Prozess, sondern
  jeder `ThinkProcessDocument` mit dieser `sessionId` bekommt die neue `projectId`. `workingProjectId`
  (Eddie foreign-spot) bleibt unangetastet, wenn gesetzt (das ist ein bewusster Fremd-Scope, kein
  Home-Projekt) — dokumentierter Sonderfall.
- **Session-Group-Membership im Quellprojekt wird entfernt** (`$pull sessionId` aus allen
  `session_groups` mit alter `projectId`). Keine Auto-Zuordnung im Zielprojekt (Session landet
  dort „Ohne Gruppe").
- **Permission:** Aufrufer braucht `Action.ADMIN` (oder Ownership) auf der Session **und**
  `Action.CREATE` auf dem Zielprojekt (analog `foreign_doc_copy`-Regel: schreiben nur wohin man
  CREATE hat). Enforcement über `PermissionService`, kein `isAdmin()`.
- **Atomarität:** Umschreiben in Reihenfolge think_processes → sessions, dann Cleanup
  (memories delete, group $pull). Jeder Schritt idempotent formuliert, damit ein Retry nach
  Teil-Fehler konvergiert. Kein Mongo-Multi-Doc-Transaktion-Zwang (Standalone-Mongo im Dev), aber
  Reihenfolge so, dass ein Abbruch keine „halb sichtbare" Session im Zielprojekt ohne Prozesse
  hinterlässt.

## 4. Was der Move genau tut

Ablauf `SessionMoveService.move(tenant, sessionId, targetProjectId, identity)`:

1. **Validieren:** Session existiert, `session.tenantId == tenant`, `targetProjectId != session.projectId`,
   Zielprojekt existiert (`ProjectService`), Permission (§3), Move-Erlaubnis (Status + kein RUNNING-Prozess).
2. **Unbind:** aktive WS-Bindung der Session lösen (`unbind` / vorhandener Mechanismus), damit kein
   Live-Client mitten im Move schreibt.
3. **Think-Processes umhängen:** für jeden `ThinkProcessDocument` mit `sessionId` →
   `projectId = targetProjectId` (via `ThinkProcessService`, Datenhoheit).
4. **Session umhängen:** `session.projectId = targetProjectId` (via `SessionService`).
5. **Aufräumen (Quellprojekt):**
   - flüchtiges session-/process-scoped Arbeitsgedächtnis löschen (via `MemoryService`,
     `INSIGHT` ausgenommen — s. §3).
   - `session_groups` mit alter `projectId`: `sessionId` aus `sessionIds` entfernen
     (via `SessionGroupService`, atomarer `$pull`).
6. **Telemetrie** (`llm_traces`/`llm_usage`/`event_log`): unangetastet (historisch, stale `projectId` ok).

Datenhoheit: `SessionMoveService` spricht ausschließlich über die zuständigen Services
(`SessionService`, `ThinkProcessService`, `MemoryService`, `SessionGroupService`, `ProjectService`),
nie direkt `MongoTemplate`/Fremd-Repository. Ggf. sind schmale neue Service-Methoden nötig
(`ThinkProcessService.retargetProject(sessionId, newProjectId)`, `MemoryService.deleteSessionScoped(...)`,
`SessionGroupService.removeSessionFromAllGroups(tenant, projectId, sessionId)`,
`SessionService.setProjectId(...)`) — jeweils im Datenhoheits-Service.

## 5. Architektur

```
vance-brain:
  session/
    SessionMoveService        (Business) — move(...) + canMove(...)
    SessionLifecycleController.move(...)  → POST /brain/{tenant}/sessions/{sessionId}/move

vance-shared:
  session/SessionService.setProjectId(...)                    (Datenhoheit)
  thinkprocess/ThinkProcessService.retargetProject(...)       (Datenhoheit)
  memory/MemoryService.deleteSessionScoped(...)               (Datenhoheit)
  sessiongroup/SessionGroupService.removeSessionFromAllGroups(...) (Datenhoheit)

client_web (vance-face):
  composables/useSessionActions.ts   → moveSession(sessionId, targetProjectId)
  Session-Menü in chat: Menüpunkt "Verschieben…" → Projekt-Picker + Warn-Confirmation-Modal
```

Der Move ist Business-Logik mit Orchestrierung über mehrere Datenhoheits-Services →
gehört nach `vance-brain` (nicht shared), im Gegensatz zum reinen Datenaustausch von
`SessionExchangeService`.

## 6. REST-Endpoint

```
POST /brain/{tenant}/sessions/{sessionId}/move
  Body: { "targetProjectId": "<ProjectDocument.name>" }
  200 → aktualisiertes Session-DTO (neue projectId)
  409 → Session läuft / hat RUNNING-Prozess (nicht verschiebbar)
  403 → keine CREATE-Permission im Zielprojekt / keine Session-ADMIN
  404 → Session oder Zielprojekt nicht gefunden
  400 → Zielprojekt == Quellprojekt / cross-tenant versucht
```

Optional additiv: `GET .../move/targets` oder Wiederverwendung des bestehenden Projekt-Listings
für den Picker (Projekte des Tenants, in denen der User CREATE hat). Kein neuer Listing-Endpoint,
wenn ein vorhandener taugt.

## 7. Web-UI

- **Menüpunkt** „Verschieben…" im Session-Kontextmenü (`useSessionActions.ts`, neben Duplicate).
  Nur sichtbar/aktiv, wenn die Session nicht läuft (Status-Gate clientseitig; Server enforced hart).
- **Modal:** Projekt-Picker (Ziel) + **Pflicht-Warnung**:
  > „Die Session verliert ihr im aktuellen Projekt aufgebautes Gedächtnis (RAG/Memories werden
  > nicht mitgenommen und im alten Projekt gelöscht) und wird aus ihrer Session-Gruppe entfernt.
  > Diese Aktion kann nicht rückgängig gemacht werden."
  + Confirmation-Button. Konsequenzen sind akzeptiert (User-Entscheidung).
- Nach Erfolg: Session verschwindet aus der aktuellen Projekt-Liste (oder View wechselt),
  `session_groups`-Ansicht refresht.
- Nur DaisyUI via `src/components/`-Primitives (`VModal`, `VSelect`, `VButton`, `VAlert`),
  keine DaisyUI-Klassen außerhalb der Komponentenbibliothek.

## 8. Mit-Aufräum-Arbeit (umgesetzt)

Beim Bauen fiel die Delete-Kaskaden-Lücke auf: `SessionLifecycleService.deleteSession` löschte
keine Memories/Session-Groups. Die im Move gebauten Service-Methoden
(`MemoryService.deleteBySession`, `SessionGroupService.removeSessionFromProject`) sind jetzt in
die Delete-Kaskade eingehängt (nach den chat_messages-/think_processes-Deletes, vor dem
Session-Row-Delete), sodass Delete und Move dieselbe Aufräum-Semantik teilen. Abgedeckt vom
Unit-Test `SessionLifecycleServiceTest.deleteSession_dropsMemoryAndClearsGroupMembership`.

## 9. Bau-Reihenfolge

1. Datenhoheits-Methoden in den shared-Services (`setProjectId`, `retargetProject`,
   `deleteSessionScoped`, `removeSessionFromAllGroups`) + Unit-Tests (Mockito/AssertJ).
2. `SessionMoveService` in vance-brain (Validierung, Orchestrierung, Reihenfolge) + Unit-Tests
   der Guard-Logik (`canMove`: Status-/RUNNING-/same-project-/cross-tenant-Fälle).
3. `SessionLifecycleController.move` + Permission-Wiring.
4. Web-UI: `moveSession` in `useSessionActions.ts` + Menüpunkt + Warn-Confirmation-Modal + Picker.
5. E2E in `qa/ai-test` (`@Tag("it")`, kein LLM): Session in Projekt A anlegen (mit Chat-Process +
   session-scoped Memory + Group-Membership) → move nach B → assert: Session.projectId == B,
   alle think_processes.projectId == B, chat_messages unverändert, session-scoped Memory in A
   gelöscht, Group-Membership in A entfernt; RUNNING-Session → 409; cross-tenant → 400.
6. Optional (§8): Delete-Kaskade um Memory-/Group-Cleanup ergänzen, wenn klein.

## 10. Offene Punkte / Grenzen

- **Gedächtnis-Verlust ist gewollt** und v1-Grenze. Falls je „Memory mitnehmen" gewünscht:
  session-/process-scoped Memories mit neuer `projectId` retargeten (analog
  `SessionDuplicationService.copyMemories`) — projekt-scoped RAG-Beiträge bleiben trotzdem im
  alten Projekt. Nicht v1.
- **Projekt-scoped RAG-Beiträge** der Session im alten Projekt (falls die Session je in den
  Default-RAG des alten Projekts geschrieben hat) sind nicht sauber attribuierbar → bleiben.
  Bewusst kein Versuch, sie zu entfernen.
- **Cross-tenant Move** nicht abgedeckt (Export/Import). Bewusst.
- **Laufende Sessions** nicht verschiebbar. Bewusst (Pod-/Lifecycle-Komplexität).
- **`workingProjectId`** (Eddie foreign-spot) bleibt unangetastet — Fremd-Scope, kein Home-Projekt.
