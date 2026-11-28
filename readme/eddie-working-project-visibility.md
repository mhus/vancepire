# Eddie Working-Project („Spot") — Liste-Markierung und Live-Push

> Eddies aktiver Projekt-Kontext heißt **Spot**: das fachliche Projekt,
> das ihr Chat-Process gerade koordiniert (`ThinkProcessDocument.workingProjectId`).
> Dieses Readme dokumentiert die beiden Erweiterungen, die den Spot für
> LLM **und** User sichtbar machen — `project_list` markiert ihn, und jede
> Spot-Bewegung wird als `working-project-changed` an alle Clients der
> Session gepusht.

## TL;DR

- **LLM-Sicht:** `project_list` liefert die Zeile des aktiven Spots mit
  `active: true` und den Spot top-level als `activeProject` — Eddie sieht
  ihren Fokus im selben Call, ohne separaten `project_current`-Round-trip.
- **User-Sicht:** Jede Spot-Bewegung — egal ob LLM-Tool `project_switch`,
  WS-Request `project-switch` (foot: `/project <name>`) oder Eddies
  DELEGATE-Side-Effect nach `project_create` — feuert ein
  `working-project-changed` an **alle** Connections der Session. Die
  Web-UI zeigt den Spot als Badge in der Editor-Topbar.

## Wie es funktioniert

### Server

- **Single Write Path:** `ThinkProcessService.setWorkingProjectId` ist die
  einzige Schreibstelle für den Spot. Sie läuft atomar über
  `findAndModify` (prior-doc zurück) und published bei **tatsächlicher**
  Änderung ein `WorkingProjectChangedEvent` (`vance-shared`, Spring
  Application-Event, nach dem Vorbild von `ThinkProcessStatusChangedEvent`).
  Ein Re-Set desselben Wertes ist ein erfolgreicher No-op **ohne** Event
  — nebenbei ist damit der frühere 500-Fehler des WS-Handlers bei
  idempotentem Switch behoben.
- **Push:** `WorkingProjectPusher` (`vance-brain`, Package `progress`,
  neben `ProcessCountsPusher`) hört auf das Event und broadcastet
  `MessageType.WORKING_PROJECT_CHANGED` mit `WorkingProjectNotification
  { sessionId, workingProject }` über den `ClientEventPublisher` an alle
  Connections der Session. Kein Coalescing nötig — Spot-Wechsel sind selten,
  und der Service schluckt No-ops. Pod-lokal wie der Counts-Push; ein
  Cross-Pod-Client bekommt den aktuellen Spot über den Initial-Push beim
  nächsten Bind.
- **Initial-Push:** `pushInitial` sendet den aktuellen Spot des
  Session-Chat-Processes einmal pro Welcome/Resume/Bootstrap an die frisch
  gebundene Connection — auch `null`, damit ein wiederverbindender
  Client einen stale Badge aus der vorherigen Verbindung verliert.
  Aufgerufen in `SessionCreateHandler`, `SessionResumeHandler`,
  `SessionBootstrapHandler` direkt neben `processCountsPusher.pushInitial`.
- **`project_list`-Markierung:** `ProjectListTool` liest den Spot aus dem
  dispatcher-gefüllten `ToolInvocationContext.workingProjectId()` (Trust-
  Boundary ist der Context, nicht ein LLM-Param). Engines ohne Spot
  (Arthur/Ford sind projekt-gebunden) sehen schlicht keine Markierung.
  Auch `project_current` bleibt unverändert.

### Client (`@vance/vance-face`)

- `src/process/workingProjectStore.ts` + `useWorkingProjectSubscription.ts`
  — identisches Muster wie `processCountsStore`: push-only, Reset bei
  Socket-Verlust, module-level reactive singleton (kein Pinia, weil nicht
  jeder MPA-Entry Pinia registriert).
- `WorkingProjectBadge.vue` — selbst-verbergender Badge (neutral, outline)
  in der `EditorTopbar`, Tooltip „Fokus-Projekt des Hubs". Gefeuerter
  i18n-Key: `workingProject.tooltip` (de/en).
- Generated TS: `WorkingProjectNotification` im `@vance/generated` (Plugin-
  Output, handgepflegter Export in `packages/generated/src/index.ts`). Die
  dort bislang fehlenden Exports `ProjectSwitchRequest`/`ProjectSwitchResponse`
  sind mit nachgetragen.

## Warum am Event und nicht an den Call-Sites gepusht wird

Es gibt drei Mutationsstellen (Tool, WS-Handler, DELEGATE-Side-Effect) —
ein Listener auf dem Service-Event deckt alle drei ab und künftige dazu,
ohne dass eine Stelle den WebSocket kennen muss. Das ist exakt das Muster
von `ThinkProcessStatusChangedEvent` → `ProcessCountsPusher`.

## Grenzen (bewusst)

- **Nur Eddie-Flächen:** Der Spot ist ein Hub-Konzept. Arthur/Ford-Trillian
  bekommen den Initial-Push mit `null` und zeigen keinen Badge.
- **Kein Schalten aus der Web-UI:** Die Web-UI ist Sicht-Konsument; sie
  rendert den Spot, setzt ihn aber nicht. Schalten läuft über den Chat
  (LLM-Tool), foot `/project` oder künftige UI-Controls.
- **Sub-Prozess-Clamp unverändert:** Worker erben das Projekt des Spawners;
  `project_switch` bleibt dort gesperrt, halluzinierte `projectId`s werden
  weiterhin erzwungen und geloggt (`EddieContext`).

## Verweise

- Spec: `specification/public/eddie-engine.md` §4.1 (Hub-Tools),
  `specification/public/websocket-protokoll.md` §6 (`project-switch`,
  `working-project-changed`)
- Implementierung: `repos/vance/server/vance-shared/.../WorkingProjectChangedEvent.java`,
  `repos/vance/server/vance-brain/.../progress/WorkingProjectPusher.java`,
  `repos/vance/client/packages/vance-face/src/process/workingProjectStore.ts`
- Tests: `ThinkProcessServiceTest` (Event-Kontrakt), `WorkingProjectPusherTest`,
  `ProjectListToolActiveSpotTest`
