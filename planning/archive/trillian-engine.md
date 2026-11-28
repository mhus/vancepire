# Trillian — Agentic User Loop (Nature-0)

> **Status: IMPLEMENTIERT 2026-06-23. Spec ist authoritative.**
> Aktueller Stand der Architektur, Tools und Lifecycle: siehe
> `specification/public/trillian-engine.md`.
> Dieses Planning-Doc bleibt als **Designprozess-Historie** liegen —
> es dokumentiert den v1→v2-Pivot (Sibling-Processes → Zwei
> Sessions), die Eddie-Pattern-Diskussion, die Stille-Post-Analyse
> bei Cross-Project, und die Bug-Fixes (projectId-Resolution,
> ProcessEvent-Persistenz, Frankie-tool-terminate-chatLog-Lücke).
> Für aktuelle Implementierungs-Details, Tool-Schemata und
> Engine-Verträge → Spec.
>
> Bei künftiger Trillian-Arbeit:
> - **Aktuelle Architektur lesen** → Spec
> - **Warum es so ist wie es ist** → dieses Doc
> - **Nature-A planen** → eigenes neues Planning-Doc anlegen
>
> ---
>
> Original-Status: **DRAFT v2 2026-06-22.** Neue Engine-Familie, eine
> Schicht über allen anderen Engines. Trillian ist kein Worker und
> keine Plan-Engine — Trillian ist ein **echter User**, der wie ein
> Mensch Sessions startet, beobachtet, korrigiert.
>
> **v2-Pivot:** Trillian-User lebt in einer **eigenen Session** mit
> eigenem Owner-User (`_trillian-0XXXX`), nicht als Sibling-Process
> der Steuer-Session. Damit ist die Identitäts- und Tool-Isolation
> strukturell statt patchhaft, und Cross-Project-Tasks werden über
> Eddie's bestehende `allowsCrossProjectSpawn`-Mechanik möglich.
> Frühere v1-DRAFT-Variante (zwei Sibling-Processes in einer Session)
> ist verworfen — siehe §15 „Was sich gegenüber v1 geändert hat".
>
> **Vision.** Trillian sitzt eine Schicht über Arthur/Eddie/Marvin/
> Frankie. Aus Trillians Sicht sind das die Werkzeuge, mit denen ein
> menschlicher User in Vance arbeitet — Trillian benutzt sie genauso,
> nur ohne Mensch davor. Observe-Think-Act-Reflect als Endlos-Loop,
> der schläft wenn nichts zu tun ist.
>
> **Evolution-Natures (A, B, C …).** Trillian wird sich
> weiterentwickeln. Statt eine Engine zu refactoren bekommt jede
> Generation eine eigene Klasse `TrillianNatureA`, `TrillianNatureB`
> usw. Test-Natures bekommen Ziffern (`0`-`9`). Damit können mehrere
> Generationen parallel laufen; Recipes binden auf konkrete Natures.
>
> **Dieses Dokument beschreibt Nature-0** — den Architektur-Spike,
> der das Konzept beweist. Persönlichkeit, Reflexion, Mode-Switch,
> Token-Budget kommen erst ab Nature-A und sind hier explizit
> **ausgeklammert**.

## 1. Motivation

Vance hat Worker (Frankie), Plan-Engines (Marvin Research-Tree,
Vogon Strategie-Runner) und Reactive-Hosts (Arthur, Eddie). Alle
brauchen einen Menschen, der sie startet und steuert. Was fehlt:
ein **User-Stellvertreter**, der proaktiv mitdenkt, Sub-Sessions
spawned, Ergebnisse validiert, und sich nur dann meldet wenn er
muss.

**Was Trillian können soll (Nature-A+ Vision, nicht Nature-0):**

- PR-Review-Watchdog
- Daily-Briefing aus mehreren Quellen
- CI/CD-Beobachter mit autonomer Reaktion
- Lange Research-Aufträge die über Tage laufen
- Cross-Project-Workflows (Mail-Filter zieht PDF aus
  `mail-collector` → legt es im richtigen Projekt-Workspace ab)

**Was Trillian explizit NICHT ist:**

- Keine neue Plan-Engine (Marvin macht Research-Trees, Vogon macht
  Strategien — Trillian *nutzt* sie als Sub-Worker).
- Kein Worker (Frankie ist Worker — Trillian *startet* Frankies).
- Kein Chat-Host (Arthur/Eddie reden mit Menschen — Trillian *ist*
  der Gegenüber).

## 2. Kern-Architektur (v2 — Zwei Sessions, Cross-Project-fähig)

Trillian besteht aus **zwei separaten Sessions** im selben Tenant
+ Projekt:

```
Tenant: acme  /  Projekt: <Mensch's aktuelles Projekt>

  Session 1 — Control
    Owner: Mensch (Session-Owner)
    Profile: foot / web  (bound connection)
    Engine: trillian-control                            ─── existiert
    Primary process: 'chat'
    Tools: task_enqueue + user_* control-tools

         │ task_request ProcessEvent (cross-session)
         ▼

  Session 2 — Trillian-User
    Owner: _trillian-0XXXX (Service-Account, ephemeral in Nature-0)
    Profile: headless  (KEINE bound connection)
    Engine: trillian-user                               ─── NEU bauen
    Primary process: 'trillian-user-loop'
    workingProjectId: <wechselt pro Task>
    Tools: project_switch, project_list, cross_doc_*,
           process_create (mit projectId), process_steer,
           process_status, process_history_text,
           peer_read_chat_memory,
           task_complete, task_failed, task_needs_input

         │ process_create(projectId=X, recipe=arthur) — pro Task
         ▼

  Worker-Process (in Trillian-User-Session, cross-project)
    Owner: _trillian-0XXXX
    projectId: <Ziel-Projekt für diesen Task — z.B. mail-collector>
    sessionId: <Trillian-User-Session> (geteilt mit Loop)
    Engine: arthur / coding / marvin / je nach Task
    Tools: voller Worker-Toolset (work_file_*, exec_*, …)
```

**Warum zwei Sessions statt zwei Sibling-Processes (v1 → v2):**

| Aspekt | v1 (Sibling-Processes) | v2 (Zwei Sessions) |
|---|---|---|
| **Identität zur Laufzeit** | `userId` aus Session = Mensch — `_trillian-*` ist Phantom | Trillian-User-Process läuft als `_trillian-*` (eigene Session, eigener Owner) |
| **Tool-Surface** | Trillian erbt foot-Connection vom Menschen → kann `client_*` direkt benutzen (Tool-Leak) | Trillian-User-Session ist headless → `client_*` failt strukturell → MUSS delegieren |
| **Chat-Pollution** | Worker-Replies leaken in Mensch-Chat | Eigene Session = eigener Chat-Container, keine Leakage möglich |
| **Cross-Project** | umständlich (Sibling-Process kann nicht trivial in fremdes Projekt) | natürlich via Eddie-Pattern (`allowsCrossProjectSpawn=true` + `workingProjectId`) |
| **Permissions/Audit** | falsche Identität, falscher Writer | korrekte Identität, korrekter Audit-Trail |

**Cross-Project ist nicht extra Arbeit** — Vance hat Eddie's
Pattern komplett: `ThinkEngine.allowsCrossProjectSpawn()`-Flag,
`workingProjectId`-Field, generische `project_*`/`cross_doc_*`-Tools.
Trillian-User aktiviert das per `roles=[trillian-user]` +
`allowsCrossProjectSpawn=true`. Mehr nicht.

## 3. Queue zwischen Control und User (cross-session)

**Mechanik:** `ProcessEvent` über `EngineMessageRouter.dispatch`. Der
Router routet by-processId (nicht by-sessionId) und durchquert
Sessions trivial. Same-Pod = lokal, Cross-Pod = WS-Tunnel.

```
ControlProcess.task_enqueue(desc)
  └─► TrillianInternalApi.dispatchTaskEvent(
         sender=controlProcessId, target=userProcessId,
         ProcessEvent(type=SUMMARY, payload={taskEvent=task_request, taskId, desc})
      )
      └─► EngineMessageRouter.dispatch(...)
          └─► User-Process Inbox (in Trillian-User-Session)
              └─► Lane-Wakeup im Trillian-User-Lane

UserProcess wake
  └─► drainPending → task_request
      └─► spawn Worker-Process (process_create mit projectId)
          └─► Worker arbeitet, terminiert DONE
              └─► ParentNotificationListener fires
                  └─► ProcessEvent zurück an Trillian-User
                      └─► Trillian-User validiert
                          └─► task_complete tool ruft dispatchTaskEvent
                              └─► ProcessEvent an ControlProcess
                                  └─► Control wake → meldet Mensch
```

Wichtig: `Inbox`/`pendingMessages` ist pro Process, nicht pro Session.
Cross-Session-Dispatch ist also strukturell ein No-Brainer — der
Router kümmert sich nur um die `processId` als Adressaten.

## 4. Control-Tools

Unverändert gegenüber v1 — ControlProcess (in Session 1) ruft Tools
die per Cross-Session-Dispatch auf den User-Process (in Session 2)
zeigen. Peer-Resolution via `engineParams.peerProcessId`.

| Tool | Implementierung |
|---|---|
| `task_enqueue(desc, priority?)` | dispatchTaskEvent (cross-session) |
| `user_stop` | `process_pause(userProcessId)` cross-session |
| `user_continue` | `process_resume(userProcessId)` cross-session |
| `user_reset` | clearPending(userProcessId) + IDLE-transition |
| `user_status` | Read auf User-Process-Document + Inbox-count |
| `user_clear` | `TrillianInternalApi.clearPending(userProcessId)` |

`process_pause`/`process_resume` arbeiten by-id und sind
session-agnostisch. Funktioniert sofort.

## 5. TrillianInternalApi — Cross-Session Peer-Resolution

**Änderung gegenüber v1:** der „same-session"-Check wird durch einen
„same-tenant"-Check ersetzt. Peer-Resolution geht über
`engineParams.peerProcessId` direkt — kein Session-Lookup.

```java
TrillianInternalService

  Optional<ThinkProcessDocument> findPeer(callingProcessId)
    // liest engineParams.peerProcessId, lädt Process by-id
    // prüft same-tenantId — Cross-Session ist OK, Cross-Tenant nicht

  Optional<String> dispatchTaskEvent(
      senderProcessId, targetProcessId,
      taskEvent, taskId, humanSummary, extraPayload)
    // unverändert — Router routet eh by-processId

  int clearPending(targetProcessId)
    // unverändert — by-process

  PeerStateSnapshot snapshotPeerState(peer)
    // unverändert

  List<ChatMessageDocument> readChatMemoryOf(
      callerProcessId, observedProcessId, limit)
    // gelockert: Cross-Session-Reads erlaubt wenn same-tenant
    // (vorher: same-session-only)
```

**Begrenzungen für Nature-0 (unverändert v1):**

- Read-only auf fremde Memory (außer Sibling-Inbox-Posts)
- Same-tenant — Cross-Tenant ist explizit kein Nature-0-Feature
- Berechtigung über User-Namens-Konvention `_trillian-*`
- In-Process-Bean (kein HTTP-Endpoint, Cross-Pod kommt Nature-A+)

## 6. Trillian-User — echter DB-User, jetzt mit Wirkung

Trillian-User wird:

- Username: `_trillian-0XXXX` (Nature-0: Prefix `0` + 4 random digits)
- Title: „Trillian 0XXXX"
- Service-Account-Konvention: `_`-Prefix, kein separates Flag
- **Tatsächlicher Owner einer eigenen Session** — das ist der v2-Punkt
- **Kein eigenes `_user_<…>`-Home-Projekt** in Nature-0. Die
  Trillian-User-Session lebt im **selben Projekt wie Control**.
  Home-Projekt kommt erst mit persistenten Trillians in Nature-A+.
- **Permissions:** in Nature-0 effektiv AllowAll (Vance läuft auf
  `AllowAllPermissionResolver`). Echte ACL für `_trillian-*` ist
  Nature-A+-Thema.
- **Audit-Trail kommt jetzt automatisch korrekt** — alle Tool-Calls
  des Trillian-User-Process tragen `_trillian-*`-Identität, weil
  Session-Owner = `_trillian-*`.

**Lifecycle:**

- Session-1-Boot mit Recipe `trillian-control` → Bootstrapper
  erzeugt `_trillian-0XXXX`-User + Session-2 (owned by ihm) +
  primary process im Loop.
- Session-1-Destroy → Cascade-Close auf Session-2 → User wird
  gelöscht. **Ephemeral in Nature-0.**

## 7. Session-Erzeugung und Recipe-Picker

**Unverändert:**

- Foot setzt `--recipe trillian-control` beim Connect
- `SessionChatBootstrapper` spawnt den Control-Chat-Process
- `TrillianSessionBootstrapper` (Listener) erzeugt zusätzlich
  Session-2 + `_trillian-*`-User

Recipe-Picker im "+"-Button bleibt Nature-0-out-of-scope für die
Web-UI (Foot reicht für Test).

## 8. Arthur-Bridge — `trillian_session_create` + `trillian_session_send`

Bleibt konzeptionell wie v1. Eine andere Engine (z.B. Arthur in
einer normalen Session) ruft `trillian_session_create(...)` →
Bootstrapper erzeugt **beide** Trillian-Sessions (Control + User)
in dem entsprechenden Projekt. `trillian_session_send(sessionId,
message)` postet als reguläre Chat-Message in den Control-Chat der
existierenden Trillian-Session.

Die Implementierung der Tools ist bereits da, der Bootstrapper-Aufruf
muss nur auf das v2-Pattern umgestellt werden.

## 9. Cross-Project via Eddie-Pattern (NEW v2)

Trillian-User-Engine setzt:

```java
@Override public boolean allowsCrossProjectSpawn() { return true; }
@Override public Set<String> roles() { return Set.of("trillian-user"); }
```

Damit:

- `process_create(projectId=mail-collector, recipe=arthur, …)` aus
  Trillian-User funktioniert sofort — Vance routed cross-project.
- `workingProjectId` auf Trillian-User-Process kann per
  `project_switch` gesetzt werden — der Trillian merkt sich pro
  Task wo er gerade arbeitet.
- `cross_doc_*`-Tools werden Trillian-User zugänglich gemacht (in
  der Engine-Default-Tool-Liste).

**Default-WorkingProject** ist Mensch's Projekt (Session-2 lebt
darin); für Cross-Project-Tasks schaltet Trillian um.

**Beispiel-Use-Case (Nature-A+, hier nur zur Illustration):**

```
Mensch → Control: "schau in mail-collector ob ein PDF von
                   ACME für windkraftwerk dabei war"
Control: task_enqueue(desc="check mails, move PDF if found")
       → ProcessEvent an Trillian-User

Trillian-User:
  - project_switch(mail-collector)
  - process_create(recipe=arthur, projectId=mail-collector,
                   goal="find PDF from ACME for windkraftwerk")
  - observe Worker → finds PDF
  - project_switch(windkraftwerk)
  - process_create(recipe=arthur, projectId=windkraftwerk,
                   goal="file the PDF in docs/incoming/")
  - observe → done
  - task_complete(taskId, result="moved 1 PDF from mail-collector
                                  to windkraftwerk/docs/incoming/")
       → ProcessEvent an Control

Control → Mensch: "Erledigt. 1 PDF verschoben."
```

## 10. Bootstrap (v2 — zwei Sessions)

```
TrillianSessionBootstrapper.onChatProcessCreated(controlSession, controlProcess) {
    if (controlProcess.recipeName != "trillian-control") return;

    // 1. _trillian-0XXXX-User anlegen
    String username = pickUniqueTrillianName(tenantId);
    UserDocument trillian = userService.createServiceAccount(username, …);

    // 2. Zweite Session erzeugen — owned by _trillian-*, headless
    SessionDocument userSession = sessionService.create(
        tenantId        = controlSession.tenantId,
        userId          = trillian.id,                  // ← echter Owner
        projectId       = controlSession.projectId,     // ← gleiches Projekt
        displayName     = "Trillian-User " + suffix,
        profile         = "headless",                   // ← keine bound conn
        clientVersion   = "trillian-bootstrap",
        clientName      = "trillian-bootstrap",
        system          = true                          // ← system-flagged
    );
    sessionService.markBootstrapped(userSession.sessionId);

    // 3. Primary process in der User-Session spawnen
    AppliedRecipe applied = recipeResolver.applyDefaulting(
        tenantId, projectId, "trillian-user", "headless", null);
    ThinkProcessDocument userProc = thinkProcessService.create(
        ..., sessionId = userSession.sessionId,
        engine = "trillian-user",
        ..., parentProcessId = controlProcess.id        // ← Eltern-Kind cross-session
    );
    sessionService.setChatProcessId(userSession.sessionId, userProc.id);

    // 4. Cross-Reference setzen (engineParams auf beiden Seiten)
    thinkProcessService.replaceEngineParams(controlProcess.id,
        merge(controlProcess.engineParams,
              peerProcessId  = userProc.id,
              peerSessionId  = userSession.sessionId,
              trillianUserName = trillian.name));
    thinkProcessService.replaceEngineParams(userProc.id,
        merge(applied.params,
              peerProcessId  = controlProcess.id,
              peerSessionId  = controlSession.sessionId,
              trillianUserName = trillian.name));

    // 5. Start auf eigener Lane
    laneScheduler.submit(userProc.id, () -> thinkEngineService.start(userProc)).get();
}

onSessionClosed(controlSession) {
    if (controlSession.chatProcess.recipeName != "trillian-control") return;
    // 1. User-Session schließen (cascade Mode-Aware)
    String userSessionId = ... // aus controlProcess.engineParams.peerSessionId
    sessionLifecycleService.close(userSessionId);
    // 2. _trillian-* User löschen
    userService.delete(tenantId, trillianUserName);
}
```

**Headless-Profile**: ggf. neuer Profile-Wert, oder existierendes
„default" reicht. Wichtig ist nur dass kein foot-WS-Binding erwartet
wird — Session-Lifecycle bleibt aktiv ohne Connection.

## 11. Was Nature-0 zu beweisen hat

Drei harte Demo-Ziele:

1. **Echte User-Identität.** Trillian-User-Process läuft als
   `_trillian-0XXXX` — sichtbar in `process_history`-Einträgen,
   Document-Writer-Identity, Audit-Logs. `userId` in
   `ToolInvocationContext` = `_trillian-*`.

2. **Cross-Project-Spawn funktioniert.** Trillian-User kann via
   `process_create(projectId=other)` einen Worker in einem fremden
   Projekt spawnen. Worker arbeitet dort, meldet zurück, Trillian
   verarbeitet das Result.

3. **TrillianInternalApi liefert echte Mehrwert-Beobachtung.**
   Trillian-User kann `readChatMemoryOf(workerProcessId)` aufrufen
   und sieht Tool-Calls *während der Ausführung*, nicht nur das
   Endresultat.

**Demo-Szenario (single-project):**

```
Mensch: "Lass eine Coding-Session ein Hello-World-Python schreiben."

Control (Session 1, Mensch's Identität):
  - klärt mit Mensch: "Soll's auf stdout 'hello world' drucken?"
  - task_enqueue(desc="...")
  → ProcessEvent an Trillian-User

Trillian-User (Session 2, _trillian-* Identität):
  - drainPending → task_request
  - process_create(recipe=coding, projectId=<Mensch's Projekt>)
       (cross-project optional — hier same project)
  - observe Worker via process_status + peer_read_chat_memory
  - validate result deterministically
  - task_complete(taskId, result="hello.py geschrieben + getestet")
  → ProcessEvent an Control

Control: "Erledigt. hello.py liegt unter /workspace/hello.py."
```

## 12. Was explizit NICHT Nature-0 ist

Alles aus dem ursprünglichen Research-Block (v3.1) bleibt
**Nature-A+-Material**:

- Persönlichkeit, Traits, Prinzipien
- Reflexions-Phasen
- Mode-Switch Low/High/Sleep mit Cadence-Tiering
- Token-Budget Soft/Hard
- Plan-Revision / Correction-Check zwischen Sub-Goals
- Trillian-User-Persistenz über Session-Destroy hinaus
- Eigenes Home-Projekt `_user_<trillian-name>` für persistente
  Trillians
- Echte ACL für `_trillian-*` (cross-project rights granular)
- Multiple Nature-Varianten parallel
- Selbst-Evolution von Traits

## 13. Implementierungs-Reihenfolge (v2)

1. **TrillianUserEngine** — neue Klasse:
   - Frankie-Pattern-Loop (drain → LLM → tools → repeat → IDLE on
     natural-stop)
   - `allowsCrossProjectSpawn=true`
   - `roles=[trillian-user]`
   - Engine-Default-Tools: project_*, cross_doc_*, process_*,
     task_*, peer_read_chat_memory, Basics — **kein** file_*,
     **kein** exec_*, **kein** client_*
2. **`trillian-user.yaml`** — Recipe für die neue Engine
3. **`_vance/prompts/trillian-user-prompt.md`** — Loop-Disziplin
4. **`TrillianSessionBootstrapper`** umbauen auf 2-Session-Pattern:
   - Eigene Session-2 erzeugen (system=true, headless)
   - Primary process in Session-2 spawnen
   - Cross-References (peerProcessId + peerSessionId) auf beiden
     Seiten setzen
5. **`TrillianInternalApi`**: Peer-Resolution auf
   engineParams.peerProcessId direkt (same-tenant statt
   same-session); readChatMemoryOf cross-session lockern
6. **`TrillianCleanupListener`**: bei Control-Session-Close auch
   User-Session schließen + User löschen
7. **hiddenFromUi-Patch zurückbauen** (wird obsolet — User-Session
   ist eh headless)
8. **Build + End-to-End-Test via Foot**:
   - Single-project: hello-world-task
   - Cross-project: Worker spawnen in fremdem Projekt (manuelle
     Validierung, kein qa-Test in Nature-0)

## 14. Entscheidungen (v2)

- **User-Naming-Pool:** Zufallsziffern, 5-stellig (Prefix `0` + 4
  random). 10k Slots pro Tenant, kein Recycling. Reicht für
  ephemerale Nature-0.
- **Home-Projekt für Trillian-User-Session:** keiner in Nature-0.
  User-Session lebt im selben Projekt wie Control. Eigenes
  `_user_<trillian-name>`-Home kommt mit persistenten Trillians.
- **Per-Task Sub-Session vs. Sub-Process:** **Sub-Process** in der
  Trillian-User-Session (Eddie-Pattern, cross-project via
  process_create). Keine neue session_create-Tool nötig.
- **Headless-Profile:** Trillian-User-Session mit `profile="headless"`
  (neuer Profile-Wert ODER existierendes "default" reicht — wird
  beim Build entschieden).
- **UserProcess-Crash:** kein Auto-Restart in Nature-0. Control
  merkt's via user_status, meldet dem Menschen.
- **Process-Visibility:** Trillian-User-Process ist in seiner
  eigenen Session — wird im `/process-list` der Control-Session
  also gar nicht erst gezeigt. Cortex-Right-Panel-Erweiterung für
  Trillian-Status kommt Nature-A+.
- **`process_steer` auf Control durch andere:** keine Einschränkung
  in Nature-0.

## 15. Was sich gegenüber v1 geändert hat

Die ursprüngliche v1-Implementierung (Sibling-Processes in einer
Session, hiddenFromUi-Flag, gemeinsamer Foot-WS) lieferte:

- ✅ Funktionierender end-to-end-Roundtrip (task_enqueue → task_done)
- ❌ Identitäts-Loch: Trillian-User-Process lief mit Mensch's userId
- ❌ Tool-Leak: Trillian-User hatte Zugriff auf `client_*`-Tools
  via geerbter foot-Connection
- ❌ Chat-Pollution: Worker-Replies sichtbar im Mensch-Chat
- ❌ Cross-Project umständlich

v2 löst alle vier Punkte strukturell — nicht patchhaft, sondern
durch saubere Session-Trennung. Die Eddie-Pattern (Cross-Project)
wird sofort aktiv und ist kein extra Aufwand.

**Was übernommen wird:**
- TrillianControlEngine + control-prompt + control-recipe
- TrillianInternalApi-Skelett (Peer-Resolution angepasst)
- Alle 6 Control-Tools (task_enqueue, user_*)
- Alle 4 User-Tools (task_complete, task_failed, task_needs_input,
  peer_read_chat_memory)
- TrillianCleanupListener (erweitert für Session-2-Close)
- Arthur-Bridge-Tools (Bootstrapper-Aufruf umgestellt)

**Was rausfliegt:**
- v1-Bootstrapper (2-Process-in-1-Session) → ersetzt durch
  v2-Bootstrapper (2-Session-Pattern)
- `hiddenFromUi`-Patch in Frankie+Bootstrapper → obsolet, kann
  zurückgebaut werden
- Frankie-als-Trillian-User → ersetzt durch eigene
  TrillianUserEngine

## 16. Referenzen

- `../../instructions/archive/trillian-engine.md` — User-Idee, Research-Block,
  Legacy-Notizen
- `specification/public/frankie-engine.md` — Vorlage für
  TrillianUserEngine-Loop
- `specification/public/eddie-engine.md` (falls existiert) — Pattern für
  Cross-Project + `workingProjectId`
- `specification/public/think-engines.md` — Engine-Registry-Pattern,
  `allowsCrossProjectSpawn`
- `specification/public/recipes.md` — Recipe-System
- `specification/public/architektur-scopes-clients.md` — Session/Process-
  Scope-Hierarchie
- `CLAUDE.md` Abschnitt „Think-Process / Scope Besonderheiten" —
  ProcessEvent, drainPending, Auto-Wakeup, Cross-Project-Spawn
