# Session Control in Insights

> Status: **UMGESETZT 2026-10-04** (alle acht Schritte — Schritt 8 am 2026-10-05; siehe §3 für den
> Ist-Stand pro Baustein). Aus `../../instructions/archive/trillian-engine.md`
> (Abschnitt „Session Control in insights"). Drei Bausteine: (1)
> Aktiv-Filter für Sessions in der Insights-Liste, (2) Engine-Stop-Buttons
> in Insights, (3) Trillian-Sicht + Kill-Switch gegen neue User-Loops.
>
> **Vorgehen:** erst Umsetzung, danach Spec. Die betroffenen Specs
> (`specification/public/trillian-engine.md`, `session-lifecycle.md`,
> `think-engines.md`) werden **nach** der Implementierung anhand des
> tatsächlich gebauten Stands ergänzt — nicht vorher mit Absichten gefüllt.
> Design-Entscheidungen und Fallstricke landen in `agent/subsystems.md`.

## 1. Was schon da ist (Ist-Stand 2026-10-04)

| Baustein | vorhanden | Quelle |
|---|---|---|
| Status-Filter in Insights | grob: `active` (alles non-`CLOSED`, Default), `all`, `closed` | `InsightsApp.vue` (`statusOptions`), `InsightsAdminController.listSessions` |
| Server seitet Status-Filter | akzeptiert schon einen **einzelnen** `SessionStatus`-Namen (`?status=RUNNING`), `all`, oder blank | `InsightsAdminController.listSessions`, `SessionService.listForInsights` |
| Session-Status-Enum | `INIT`, `RUNNING`, `IDLE`, `SUSPENDED`, `ARCHIVED`, `CLOSED`; `RUNNING`/`IDLE` sind derived rollups über die Engine-Status | `vance-api` `SessionStatus` |
| Prozess-Stop im Web | `ProcessPanel.vue` hat pause/resume/stop → WS `process-stop` | `vance-face` `ProcessPanel.vue`, `ProcessStopHandler` |
| Stop-Semantik | `engine.stop(process, ctx)` → `CLOSED` + `closeReason=STOPPED`, final; prompter Abbruchkanal ist das out-of-band `requestHalt`-Flag; Lane-Opt-out (`bypassesLane`) verhindert, dass ein Stop hinter dem zu stoppenden Turn ansteht | `specification/public/think-engines.md`, `engine-commands.md` §5 |
| Escape in foot | feuert fire-and-forget `process-stop` (derselbe Pfad wie der Stop-Knopf, **nicht** härter) | `ChatInputService` |
| Trillian-Steuerung | `//trillian stop` (Worker → `PAUSED`), `info`/`queue`/`task`/`continue`/`clear`/`attr`; `TrillianInternalApi` liefert Inbox-Tiefe, Attribute, Task-Worker | `specification/public/trillian-engine.md` §6a |
| Trillian-Erkennung | Control-/User-Session-Paar, `system=true`, `_trillian-<nature>-<n>`-Service-Accounts | `TrillianSessionBootstrapper` |
| Trillian-Modell-Gate | `trillian.allowed-models` — Loop startet nicht, Chat sagt warum (self-healing) | `TrillianModelGate` |
| Kill-Switch „keine neuen Loops" | **fehlt** | — |
| Force-Stop (Turn-Cancel) | **fehlt** — heute ist `stop` die härteste Stufe | — |

## 2. Konzept

### 2.1 Aktiv-Filter (zwei Level)

Der Filter bekommt vier Optionen, das Server-Vokabular ist bereits da:

| UI-Option | Status-Menge | Anmerkung |
|---|---|---|
| **laufend** | `INIT`, `RUNNING`, `IDLE` | neuer Default — lebendig, auch wenn gerade nichts passiert |
| **aktiv** | `RUNNING` | nur was wirklich rechnet |
| **alle** | `all` | wie heute |
| **geschlossen** | `CLOSED` | wie heute |

`SUSPENDED` und `ARCHIVED` fallen bewusst aus „laufend" heraus: sie sind
nicht tot, aber auch nicht laufend. Wer sie sucht, nimmt „alle".

Server: `listSessions` akzeptiert künftig eine **kommaseparierte Menge**
(`?status=INIT,RUNNING,IDLE`) zusätzlich zum bestehenden Einzelwert und
`all`. Blank bleibt das heutige Verhalten (non-`CLOSED`) — abwärtskompatibel
für bestehende Aufrufe; die UI-Default-Option „laufend" sendet die Menge
explizit.

### 2.2 Engine-Stop in Insights

Zwei Stufen (Claude-Code-Muster), als Buttons auf Prozess-Ebene und
pauschal auf Session-Ebene („alle Prozesse stoppen"):

1. **Stop** — vorhandener Pfad: `engine.stop` → `CLOSED` +
   `closeReason=STOPPED`, `requestHalt` läuft mit. Deckt den Normalfall ab.
2. **Force** — härter: `requestHalt` **sofort** + Abbruch des laufenden
   Turns (LLM-Call canceln, laufende Tool-Calls als abgebrochen markieren),
   Process → `CLOSED` mit neuem `closeReason=FORCE`. Angezeigt/aktiv nur,
   wenn nach Stop kein `CLOSED` kam.

Offene Design-Frage, vor Force zu klären: was passiert mit einem halb
ausgeführten `exec_run` auf foot (Prozess bleibt laufen?) und mit halben
Doc-Writes (Document-Service-Locks)? Force muss definiert sein, nicht
geraten. **Umsetzungsreihenfolge: Stop-Button zuerst, Force als zweiter
Schritt nach dieser Klärung.**

Surface: die `InsightsAdminController` bleibt read-only — die Mutationen
kommen in einen eigenen kleinen Control-Endpoint (gleiches
`Action.ADMIN`-Gate wie der Lesepfad) und nicht in den Read-Only-Controller.
Begründung: die Read-Only-Garantie des Insights-Surface soll als Eigenschaft
lesbar bleiben.

### 2.3 Trillian: eigene Sicht + Kill-Switch

**Sicht.** Eigener Bereich in Insights (Tab „Trillian") statt Mischer in
der Session-Liste. Pro Trillian das Paar (Control-Session + User-Session),
Inbox-Tiefe, Loop-Status (`IDLE`/`PAUSED`/…), Attribute, laufende
Task-Worker. Daten kommen aus `TrillianInternalApi` (das `//trillian info`
liefert, muss nur als DTO durchgereicht werden). Buttons: `stop`/`continue`
(siehe §2.2, identische Semantik wie `//trillian stop`).

**Kill-Switch.** Setting `trillian.enabled` (Boolean, Scope-Cascade
Tenant → Project, Default `true` — Vorbild: `trillian.allowed-models`,
`wowbagger.allowed-models`). Geprüft an zwei Stellen:

- `TrillianSessionBootstrapper.maybeBootstrap` — kein neuer User-Loop beim
  Bootstrap einer Control-Session;
- Tool `trillian_session_create` — kein Spawn über den Tool-Weg.

Bewusst **keine** Kaskade auf laufende Loops: ein globaler Toggle killt
keine fremde, evtl. fast fertige Arbeit. Dafür gibt es `stop`/`force`.
Bei gesperrtem Gate sagt der Chat warum (wie beim Modell-Gate, das
Self-Healing-Pattern: Einstellung fixen, nächster Turn baut den Loop).

### 2.4 Sharing-Toggle in Insights

Der Session-Header in Insights braucht neben Stop/Force/Export auch den
Toggle für `allowMultipleClients` — „shared" heißt: jede Verbindung im
Tenant darf beitreten (`specification/multi-user-sessions.md` §1).
Gleiche Aufteilung wie §2.2: `InsightsAdminController` bleibt read-only,
die Mutation liegt in `SessionSharingAdminController`
(`POST /admin/sessions/{id}/sharing`, Body `{"shared": true|false}`,
`Action.ADMIN`). Der explizierte Zielzustand macht den Endpoint
idempotent; Antwort 204, der neue Zustand steht im Read-Pfad
(`SessionInsightsDto.allowMultipleClients`).

**Admin-gated, nicht owner-gated** — wie `EngineStopAdminController`:
diese Fläche administriert *fremde* Sessions. Der Owner-Toggle bleibt auf
den Owner-Pfaden (`session-metadata-patch` WS /
`PATCH /sessions/{id}/metadata`). Zwei Guards vor dem Flip: `CLOSED` wird
mit 409 abgelehnt (da ist niemand mehr zuzulassen) und System-/Hub-
Sessions bleiben privat — derselbe Guard, den `SessionService.patchMetadata`
schon zieht, hier nur explizit als 409 statt als stille No-Op.

## 3. Umsetzungs-Reihenfolge

- [x] 1. Planung (diese Datei)
- [x] 2. Aktiv-Filter (Server: Status-Menge, Client: Dropdown + i18n) — erledigt 2026-10-04,
      inkl. Bugfix: die Status-Badges prüften auf `OPEN` (altes Vokabular) und
      zeigten damit jede Session als `closed`; jetzt `sessionBadgeClass()`.
- [x] 3. Kill-Switch `trillian.enabled` (Setting + zwei Gate-Stellen + Chat-Hinweis) —
      erledigt 2026-10-04: `TrillianActivationGate` + `SettingService
      .getBooleanValueUserProjectCascade`, Gate in `TrillianSessionBootstrapper.doBootstrap`
      (suppressLoop, self-healing) und fail-fast im `trillian_session_create`-Tool.
- [x] 4. Trillian-Sicht in Insights — erledigt 2026-10-04: 5 DTOs in `vance-api`
      (`TrillianInsightsDto` + Control/Worker/TaskWorker/PendingEntry),
      `TrillianInsightsService` (Read-Twin von `//trillian info`),
      `ThinkProcessService.findByTenantAndEngine`, `GET /admin/trillian`,
      `TrillianLoopController` (pause/resume über `pausePeer`/`resumePeer`,
      Antwort = frischer Paar-Zustand), Tab `TrillianTab.vue` +
      `useTrillianInsights.ts`. Task-Worker-Definition in
      `TrillianInternalApi.listTaskWorkers` — `//trillian info` rendert
      dasselbe.
- [x] 5. Stop-Button in Insights — erledigt 2026-10-04: `EngineStopAdminController`
      (`POST /admin/processes/{id}/stop|force-stop` und
      `POST /admin/sessions/{id}/stop|force-stop`, `Action.ADMIN`),
      `SessionLifecycleService.stopAllInSession` (inkl. Chat-Prozess,
      parallele Lanes), Buttons an Session-Header + Prozess-Overview,
      `useInsightsControl.ts` (Write getrennt vom Read-Composable).
- [x] 6. Force-Stop — erledigt 2026-10-04. Die offene Frage aus §2.2 hat sich
      über die vorhandenen Primitive beantwortet statt über eine Abwägung:
      `requestHalt` + `CLOSED` off-lane + `laneScheduler.forget`, kein
      `engine.stop`; halb ausgeführte Tool-Calls/Doc-Writes bleiben liegen
      (Schnitt, kein Rollback) — so dokumentiert in session-lifecycle §12.1.
      Neu: `CloseReason.FORCE`; die exhaustiven Switches über das Enum haben
      die vier Anpassungsstellen beim Bauen selbst gefunden.
      **Abweichung:** beide Buttons sind dauerhaft sichtbar (statt „Force erst
      nach erfolglosem Stop") — eine statische UI sieht keinen feststeckenden
      Prozess, die Entscheidung liegt beim Operator.
- [x] 7. Spec anhand des gebauten Stands — erledigt 2026-10-04:
      `session-lifecycle.md` (§3 closeReason vollständig, §12.1 Stop/Force,
      §12.2 Admin-Stop-Surface), `think-engines.md` (closeReason-Zeile),
      `trillian-engine.md` (neu §6b: Insights-Sicht, pause/resume, beide
      Gatter inkl. `trillian.allowed-models`), Design-Entscheidungen →
      `agent/subsystems.md`.
- [x] 8. Sharing-Toggle in Insights — erledigt 2026-10-05:
      `SessionSharingAdminController` (`POST /admin/sessions/{id}/sharing`,
      `Action.ADMIN`, Guards CLOSED/System), `SessionInsightsDto
      .allowMultipleClients`, Button im Session-Header (`InsightsApp.vue`),
      `useInsightsControl.setSharing`.

Nach jedem Schritt: `./wb build > /tmp/build.log 2>&1`. Unit-Tests zum
mitgelieferten Code (brain/shared/face). `wb qa` nur auf Aufforderung.

## 4. Abgrenzung — bewusst nicht hier

- **Kein Live-Push der Session-Liste.** Insights bleibt Pull; Polling beim
  Offenhalten reicht fürs Erste. Kein neuer Wire-Pfad.
- **Keine generische Prozess-Steuerung für alle Surfaces.** Der
  Control-Endpoint ist Admin-Surface für Insights; Cortex/`ProcessPanel`
  bleibt beim WS-Weg. Wenn ein zweiter Konsument kommt, wird das Vokabular
  (`RunAction`) daraus extrahiert — nicht vorher (Vorbild: runs-View).
- **Kein „Trillian global hart stoppen"-Button.** Der Kill-Switch sperrt
  Neustarts; laufende Loops werden einzeln gestoppt (nachvollziehbar, was
  gestorben ist).