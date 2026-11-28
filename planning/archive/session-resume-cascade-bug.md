# Session-Resume-Cascade fehlt — Reconnect lässt Processes in SUSPENDED hängen

**Status (2026-05-26):** Bug bestätigt im Live-System. Spec §10 vorhanden, REST-Endpunkt + Auto-Restart fehlen, der WS-`session-resume`-Handler bindet zwar die Connection neu, ruft aber keinerlei Engine-Resume — die Pending-Queue füllt sich, kein Turn läuft.

## Symptom

Beim heutigen LinkPreview-Smoke-Test fiel das auf:

- Brain-Restart um 10:21:16 (frischer Boot — kein vorheriges Brain).
- User reconnected um 10:21:20 → Session `sess_320e55f59a094ebf99b764ac3facbff2` wird via `session-resume` WS-Frame an die Connection gebunden, Project-Claim setzt durch.
- User schreibt im Web-UI Chat. Im Log:
  ```
  10:21:40 Pending append id='6a0f0ab5d08ba2e113a9c79a' type=USER_CHAT_INPUT
  10:21:40 runTurnNow skipped id='6a0f0ab5d08ba2e113a9c79a' status=SUSPENDED
  10:22:40 Pending append id='6a0f0ab5d08ba2e113a9c79a' type=USER_CHAT_INPUT
  10:22:40 runTurnNow skipped id='6a0f0ab5d08ba2e113a9c79a' status=SUSPENDED
  ```
- User-Erfahrung: „Ich schreibe im Chat aber nichts passiert."

Workaround heute: neue Session öffnen (alter Process bleibt SUSPENDED in Mongo).

## Diagnose

Spec `session-lifecycle.md` §10.2 verlangt:

```
POST /brain/{tenant}/session/{sessionId}/resume
```

— generisch für alle Suspend-Causes (`IDLE`, `DISCONNECT`, `FORCED`). Resultat soll sein: Engines → `IDLE`, Pending drainen, Runtime-Felder null.

**Was fehlt im Code:**

| Spec | Code | Status |
|---|---|---|
| `POST /sessions/{id}/resume` REST-Endpoint (§10.2) | — | **fehlt** |
| `SessionLifecycleService.resumeSessionCascade(sessionId)` | — | **fehlt** (Pendant zu `suspendCascade`, §10.2 sagt „Wirkt wie der Auto-Restart-Schritt") |
| Auto-Restart bei Brain-Boot für `suspendCause=FORCED` (§10.1) | — | **fehlt** (separate Subroutine im `ProjectStartupReclaimer`-Pfad geplant) |
| WS `session-resume`-Handler ruft Engine-Resume | nur `tryBind` + `bindSession` (`SessionResumeHandler.java` Z. 97–113) | **bricht** — Bind passiert, Engines bleiben SUSPENDED |

Vorhandene Bausteine:

- `SessionLifecycleService.suspendCascade(sessionId, cause)` — der Symmetrie-Partner, geht Process-für-Process durch und ruft `engines.suspend(p)` (Z. 109–152).
- `SessionLifecycleService.resumeProcess(process, eventEmitter)` — Pro-Process-Resume, setzt `SUSPENDED|PAUSED → IDLE`, `clearHalt`, schedules turn (Z. 395–418). **Wird heute nur vom `ProcessResumeTool` aufgerufen** — also nur, wenn die Engine selbst per Tool-Call den Resume triggert. Beim WS-Reconnect läuft der Code nicht durch.

## Hypothese — wer den Process tatsächlich SUSPENDED hat

Der Process war beim Brain-Boot bereits SUSPENDED in Mongo. Mögliche Ursachen (irrelevant für den Fix, relevant fürs Verständnis):

1. **Idle-Cascade** vom letzten Run (arthur.yaml `web.idleTimeoutMs: 1800000` = 30 min). Idle-Sweeper hat irgendwann zwischen 08:53 (letzte Aktivität) und heute Brain-Start gefeuert.
2. **Pod-Shutdown-Cascade** (FORCED), wenn Brain regulär heruntergefahren wurde. Würde §10.1 Auto-Restart triggern, wenn das implementiert wäre.

Beide enden im selben Bug: nach Reconnect läuft kein Resume-Cascade.

## Fix-Vorschlag — drei Schritte

### Schritt 1 (klein, akut) — `SessionLifecycleService.resumeSessionCascade`

Implementierung als Pendant zu `suspendCascade`:

```java
public void resumeSessionCascade(String sessionId) {
  SessionDocument session = sessionService.findBySessionId(sessionId).orElse(null);
  if (session == null) return;
  if (session.getStatus() == SessionStatus.CLOSED
      || session.getStatus() == SessionStatus.ARCHIVED) return;
  List<ThinkProcessDocument> processes = thinkProcessService.findBySession(
      session.getTenantId(), sessionId);
  List<CompletableFuture<Void>> futures = new ArrayList<>();
  for (ThinkProcessDocument p : processes) {
    if (p.getStatus() != ThinkProcessStatus.SUSPENDED) continue;
    futures.add(laneScheduler.submit(p.getId(), () -> {
      try {
        engines.resume(p);  // engine.resume(...) auf der Lane
      } catch (RuntimeException e) {
        thinkProcessService.updateStatus(p.getId(), ThinkProcessStatus.IDLE);
      }
      return null;
    }));
  }
  joinAll(futures);
  // Session-Status rollback aus SUSPENDED. Runtime-Felder nullen.
  sessionService.resumeFromSuspend(sessionId);
  // Pending drainen: pro Process scheduleTurn nach dem Lane-Resume.
  for (var p : processes) eventEmitter.scheduleTurn(p.getId());
}
```

Voraussetzung: `ThinkEngineService.resume(process)` existiert (sollte da sein — Symmetrie zu `engines.suspend`); `SessionService.resumeFromSuspend` muss vermutlich neu (siehe `suspend(sessionId, cause, ...)` als Anker).

### Schritt 2 — WS `session-resume`-Handler erweitern

In `SessionResumeHandler.handle()` nach dem `tryBind` und vor dem Reply: wenn der Session-Status `SUSPENDED` ist (oder einer der Processes), `lifecycleService.resumeSessionCascade(sessionId)` aufrufen. Idempotent: bei nicht-SUSPENDED no-op.

Vorsicht: zwei Auslöser dann für resume — WS-Reconnect und der zukünftige REST-Endpoint. Pfad zentralisieren in `lifecycleService` (gemacht über Schritt 1), Handler ruft nur dort hin.

### Schritt 3 — REST-Endpoint + Auto-Restart (Spec §10)

Im `SessionLifecycleController`:

```java
@PostMapping("/{sessionId}/resume")
public ResponseEntity<Void> resume(...)
```

Auth wie `archive`/`reactivate` (Owner-or-Admin). Body: leer. Ruft `lifecycleService.resumeSessionCascade(sessionId)`.

Auto-Restart §10.1 als separater Service `ForcedSessionAutoRestartService`, gehookt nach `ProjectStartupReclaimer` im Boot-Pfad. Liest `vance.session.auto-restart-forced.*` aus `application.yaml`, Default `enabled: false`. Iteriert Sessions mit `status=SUSPENDED` + `suspendCause=FORCED` im Owner-Set des Pods, ruft `resumeSessionCascade` mit `max-concurrent`/`delay-between-ms`-Drossel.

## Tests

| Test | Wo | Was |
|---|---|---|
| `SessionLifecycleServiceTest.resumeSessionCascade_movesSuspendedProcessesToIdle` | `vance-brain/src/test/.../session/` | Mongo-Setup mit zwei SUSPENDED Processes → resume → beide IDLE, Status der Session non-SUSPENDED |
| `SessionResumeHandlerTest.resume_alsoResumesSuspendedEngines` | gleicher Bereich | WebSocket-Mocks: SUSPENDED Session → `session-resume`-Frame → Bind erfolgt **und** Processes sind IDLE |
| `SessionLifecycleControllerTest.postResume_callsCascade` | gleicher Bereich | REST `POST /sessions/{id}/resume` → 204, Service-Call verified |
| Optional: ein E2E in `qa/ai-test/` (mit `wb qa`) der eine Idle-Suspension simuliert + Reconnect prüft. **Opt-in**, nicht in der Standard-Pipeline. |

## Akzeptanzkriterien

- WS-Reconnect auf eine SUSPENDED Session reaktiviert die Engines silent — User-Input nach Reconnect landet sofort im Turn-Pipeline.
- `POST /sessions/{id}/resume` REST-Endpunkt funktioniert generisch (alle Suspend-Causes).
- Auto-Restart-Flag (Default off) bei Brain-Boot resumed `FORCED`-suspendierte Sessions mit Throttling.
- Spec §10 ist nicht mehr drift zur Implementierung.

## Nebenbefund — `idleTimeoutMs`-Werte

Arthur web-Profile (`arthur.yaml`) hat `idleTimeoutMs: 1800000` = 30 Min. Beim Smoke-Testen ärgerlich kurz — User geht 30 Min Mittagspause, Session weg. Nicht Teil dieses Bugs, aber wert zu hinterfragen, ob 30 Min für Web-UI realistisch ist oder 2–4 h sinnvoller wären. Separat zu entscheiden.

## Verweise

- Spec: `specification/public/session-lifecycle.md` §10.1 (Auto-Restart), §10.2 (Manual-Resume), §3 (Engine-Status `SUSPENDED`)
- Code: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/session/SessionLifecycleService.java` (suspendCascade als Symmetrie-Anker, resumeProcess als Pro-Process-Vorlage)
- Code: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/session/SessionLifecycleController.java` (Endpunkt-Layout)
- Code: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/ws/handlers/SessionResumeHandler.java` (WS-Bind ohne Cascade)
- Trigger-Log: `vance-brain.log` Z. 65–72 (Pending append + runTurnNow skipped status=SUSPENDED nach Reconnect)
