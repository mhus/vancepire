# Session Takeover — Confirmed Takeover statt Silent-Kick

## Problem

Zwei Clients desselben Users auf derselben Session (zwei Browser-Fenster, Foot + Web,
zwei Tabs) haben sich gegenseitig im ~3-Sekunden-Takt die Session weggenommen:

- `SessionResumeHandler` / `SessionBootstrapHandler` machten für den Owner
  **bedingungslos** `tryBindWithUserTakeover(...)`.
- `SessionConnectionRegistry.register(...)` kickt jede ältere Verbindung desselben
  `userId` (`KICKED_OLD` → `closeKicked` → WS-Close **1008 "Replaced by newer
  connection of the same user"**).
- Der gekickte Client reconnected automatisch und resumed erneut → kickt zurück →
  **Endlos-Loop**. Diagnose per WS-Spy (Close-Code 1008) + Brain-Log (resume→kicked-old
  im Wechsel 1s/2s = zwei versetzte 3s-Zyklen).

Der `client-tool-register`-Fehler in der Browser-Console war nur **Folge**: der Cortex-
Tool-Attach lief bei jedem frischen Socket dem Session-Bind voraus und bekam ein 403
"requires a bound session". Nicht der Root Cause.

## Lösung — beide Seiten laufen durch denselben Pfad

**Kein Auto-Takeover mehr.** Resume/Bootstrap wird immer erst ohne Takeover versucht.
Hält eine **lebende** Sibling-Connection desselben Users die Session, antwortet der
Server mit **409 `session_bound_elsewhere`** statt still zu kicken. Ein **stale**
Vorgänger (Socket schon zu, nur Registry-/Mongo-Leiche) ist kein Konflikt → bindet
automatisch, damit normale Netz-Reconnects nie fragen.

Der Loop bricht, weil vor jedem echten Takeover eine **menschliche Bestätigung** steht.
Der Loser reconnected ganz normal, landet im 409 und **bleibt im Dialog stehen** statt
zurückzuklauen — kein Spezial-Handling des 1008-Close nötig.

### Contract (`vance-api`)

- `SessionResumeRequest.takeover` / `SessionBootstrapRequest.takeover` — Default `false`.
- `ErrorData.reason` (+ Konstante `REASON_SESSION_BOUND_ELSEWHERE`) — maschinenlesbarer
  Diskriminator, weil `409` mehrere Fälle abdeckt (Pod-Redirect, private Session
  fremder User, live Sibling desselben Users).

### Server (`vance-brain`)

- `SessionResumeHandler` + `SessionBootstrapHandler.resumeAndBindSession`: Live-Sibling-
  Guard via `connectionRegistry.findForUser(sessionId, userId).map(isOpen)`. `!takeover`
  + live → 409 `session_bound_elsewhere`. `takeover` → Kick wie bisher.
- `WebSocketSender.sendError(..., reason)`-Overload.
- Interner Eddie-Worker-Bind (`EddieWorkerConnection`) setzt `takeover:true` — Maschine-
  zu-Maschine-Reconnect auf eine eigene headless Worker-Session, kein 409.

### Web (`vance-face`)

- `wsConnectionStore`: resume immer `takeover:false` (aktiver Open **und** Reconnect).
  409 → reaktives `bindConflict` gesetzt, **kein** Auto-Retry. `takeoverSession()`
  (resume `takeover:true`) / `dismissBindConflict()` (löscht `desiredSessionId`, damit
  ein späterer Reconnect den Dialog nicht neu aufpoppt).
- Globaler `SessionTakeoverDialog` in `EditorShell` (deckt Cortex + Chat) → *"Session
  woanders geöffnet — hier übernehmen?"*.
- `CortexChatPanel`: Tool-Attach gated auf `activeSessionId === sessionId` (behebt den
  `client-tool-register`-Folgefehler); 409 `session_bound_elsewhere` überlässt die UX
  dem globalen Dialog statt der lokalen "occupied"-Meldung. Gleiches in `ChatApp`.

### Foot

- `/session-resume [id] [--takeover]` und `/session-bootstrap @id … [--takeover]`:
  User bekommt bei 409 eine klare Anleitung, den Aufruf mit `--takeover` zu wiederholen
  (rein user-ausgelöst, kein Dialog).
- Daemons (`profile=daemon`) übernehmen automatisch (Loop-Risiko dort bewusst akzeptiert,
  da keine interaktive Bestätigung möglich).
- `BrainException` trägt jetzt `reason`.

## Nicht abgedeckt / bewusst offen

- `HubSlashCommand` / `SwitchToHandler` (Foot) senden weiter `takeover:false` — bei einem
  brain-getriebenen Switch ist stilles Verweigern (409) sicherer als stiller Kick, und
  es gibt keinen sinnvollen Flag-Mechanismus.
- Cross-Pod: der Live-Sibling-Check ist Home-Pod-lokal (die Connection lebt auf dem
  Home-Pod der Projekt-Session; fremde Pods laufen vorher in den Redirect-409).
