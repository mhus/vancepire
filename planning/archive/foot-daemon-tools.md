# Foot-Daemon Tools

> **Ziel:** Ein Foot, der dauerhaft als Daemon auf einem Server / einer
> Workstation läuft, stellt seine Client-Tools (Exec, FS, JS, …)
> projektweit zur Verfügung — auch für Sessions, an denen der Daemon
> selbst nicht hängt. Damit kann Vance einen entfernten Rechner
> fernsteuern, indem ein Chat-Worker `server_prod_01__exec` aufruft
> und das Brain die Anweisung an den dort wartenden Daemon weiterleitet.

## 1. Idee in einem Satz

**Ein Foot mit `profile=daemon` registriert sich projekt-scoped beim
Brain, ein `foot_daemon`-ServerTool surfaces dessen Tools dynamisch
als Sub-Tools, und Invokes routen via die existierende
`ClientToolChannel`-Plumbing — nur dass die Ziel-WS-Session aus einer
neuen `DaemonRegistry` statt aus der eigenen Session kommt.**

## 2. Was wir _nicht_ bauen

- **Kein Inter-Pod-Bridging.** Daemons sind project-scoped; das Projekt
  hat einen Home-Pod; der Foot landet via existierende Routing-Logik
  auf diesem Pod; alle Chat-Sessions des Projekts liegen ebenfalls auf
  diesem Pod. Cross-Session-Invoke ist damit ein **in-memory Lookup**,
  kein verteiltes Messaging-System.
- **Keine Cascade-Sichtbarkeit.** Ein Daemon ist nur in dem einen
  Projekt callable, in dem er registriert ist. Cascade wäre gefährlich
  — daemons können `exec` und alles was darauf folgt. „Server für zwei
  Projekte" löst sich durch zwei Daemon-Registrierungen oder zwei
  Foot-Prozesse, nicht durch DSL-Komplexität.
- **Kein Streaming-Protokoll.** Exec ist heute schon poll-based
  (`client_exec_run` returnt entweder Complete-Result oder
  `RUNNING+jobId`, der Agent pollt via `client_exec_status/tail`). Das
  reicht weiter, neuer Protokoll-Pfad wäre Overkill.
- **Keine Mongo-Persistenz der Registry.** Daemons leben mit ihrem
  WS-Connect — bei Disconnect ist der Eintrag weg. Re-Connect ist
  einfach ein neuer Eintrag. Stale-Caching von Tool-Manifesten ist
  optional, separat verhandelbar in Phase C.

## 3. Was wir _nicht extra_ bauen — Reuse

| Existiert schon | Wird genutzt für |
|---|---|
| WS-Protokoll `CLIENT_TOOL_REGISTER` / `CLIENT_TOOL_INVOKE` / `CLIENT_TOOL_RESULT` | Daemon registriert sein Manifest beim Welcome; Brain ruft Tools darüber auf. Kein neues Wire-Format. |
| `ClientToolChannel.sendInvoke(wsSession, …)` | Cross-Session-Invoke: Brain greift die WS des Daemons aus der Registry und sendet exakt dieselben Envelopes. |
| `ClientToolResultHandler` | Result-Routing per `correlationId` funktioniert session-agnostisch — keine Änderung. |
| Foot-side `ClientTool`-Beans (`ClientExecRunTool` etc.) | Werden vom Daemon-Modus unverändert benutzt. Der Daemon ist „ein Foot der per Default still ist". |
| Projekt-Home-Pod-Routing | Daemon-WS landet auf demselben Pod wie die Chat-Sessions des Projekts. |
| ServerTool / `ToolType`-Registry | `foot_daemon` ist ein neuer `ToolType` neben `rest_api`, `mcp`, `doc_lookup`. Discovery, Cascade, Labels, primary-Flag — alles erbt. |

## 4. Datenmodell

### 4.1 Daemon-Profil

Foot-CLI bekommt neue Flags:

```bash
vance-foot --profile daemon \
           --tenant acme \
           --project ops \
           --name server-prod-01 \
           --brain-url ws://brain.acme.internal:9990 \
           --token <service-account-jwt>
```

- `profile=daemon` schaltet die TUI komplett aus, foot läuft headless,
  konsumiert keinen Stdin, loggt nach `~/.vance/foot-daemon.log`.
- `--project` ist Pflicht. User-Projekte (`_user_*`) werden im
  Welcome-Handshake hart abgelehnt — siehe §5.
- `--name` ist project-eindeutig (siehe Name-Kollision §5.3).
- Auth bleibt wie heute: JWT via WS-Handshake. Service-Tokens für
  headless-Daemons sind aus der bestehenden User-Token-Logik
  ableitbar (User mit `service-account`-Flag, lange Lebensdauer);
  kein neuer Auth-Pfad.

### 4.2 Welcome-Message-Erweiterung

`vance-api/ws/WelcomeData` (bzw. das Pendant im Hello-Pfad) kriegt
optionale Felder:

```java
@Nullable String profile;        // null | "default" | "daemon"
@Nullable String daemonName;     // nur bei profile=daemon
```

Brain-Seite parst, validiert, und legt bei `daemon` einen
Registry-Eintrag an (statt eine normale Chat-Session zu bootstrappen).

### 4.3 DaemonRegistry (Brain-side, per Pod)

```java
@Service
public class DaemonRegistry {

    public record DaemonKey(String tenantId, String projectId, String daemonName) {}

    public record DaemonRef(
            WebSocketSession wsSession,        // identifies the daemon's WS
            List<ClientToolManifestEntry> manifest,
            Instant registeredAt,
            Instant lastSeenAt) {}

    private final Map<DaemonKey, DaemonRef> byKey = new ConcurrentHashMap<>();

    public Optional<DaemonRef> find(DaemonKey key) { ... }
    public boolean register(DaemonKey key, DaemonRef ref) { ... }   // first-wins, see §5.3
    public void touch(DaemonKey key) { ... }                         // bump lastSeenAt
    public void unregister(WebSocketSession session) { ... }         // disconnect-hook
    public List<DaemonRef> listInProject(String tenantId, String projectId) { ... }
}
```

In-Memory, kein Mongo. Lebensdauer = WS-Lebensdauer.

### 4.4 `foot_daemon` ServerTool-Type

Neuer `ToolType`-Wert + ein `FootDaemonToolSource implements ToolSource`
(neben `RestApiToolSource`, `McpToolSource`, …). Config-Beispiel:

```yaml
# server-tools/server_prod_01.yaml — lebt in Project 'ops'
name: server_prod_01
type: foot_daemon
description: >
  Remote shell + FS auf dem Produktions-Server. Backend: foot-daemon
  registriert als 'server-prod-01' im Projekt 'ops'. Tools sind
  unavailable wenn der Daemon offline ist.
parameters:
  daemonName: server-prod-01
  exposedTools:                  # optional whitelist
    - client_exec_run
    - client_exec_status
    - client_exec_tail
    - client_fs_read
    - client_fs_write
  staleAfterSeconds: 0           # 0 = sofort verschwinden bei disconnect (v1-default)
enabled: true
primary: false
labels: [remote, server, infra]
promptHint: |
  ## Remote server: prod-01

  Available: shell exec, FS read/write — every call runs on
  prod-01.acme.internal. Use `server_prod_01__client_exec_run` for
  one-shot commands; for long-running, poll with `*__client_exec_status`.
```

Sub-Tools surface als `<configName>__<toolName>`:
- `server_prod_01__client_exec_run`
- `server_prod_01__client_exec_status`
- `server_prod_01__client_fs_read`
- …

Die Sub-Tool-Schemas werden 1:1 aus dem Daemon-Manifest übernommen
(Description, Input-Schema, Labels). Der Brain bringt keine
Sub-Tool-Spezifikationen mit — der Daemon weiß was er kann.

## 5. Routing & Lifecycle

### 5.1 Connect-Flow

```
foot:   WS connect → CONNECT {tenant=acme, profile=daemon, project=ops, daemonName=server-prod-01}
brain:  validate auth + project exists + project not _user_*
        → route WS to project's home pod (existing logic)
[home-pod]:
        → WELCOME {...}
foot:   CLIENT_TOOL_REGISTER {manifest: [client_exec_run, client_fs_read, …]}
brain:  daemonRegistry.register(DaemonKey(acme, ops, server-prod-01), DaemonRef(...))
        → if collision: log.warn + reject manifest (first-wins, §5.3)
brain:  → SERVER_TOOL_INVALIDATE_CACHE on the project's tool registry
        (so the new sub-tools become visible immediately)
```

### 5.2 Project-Validation

User-Projekte rejekten:

```java
if (projectId.startsWith("_user_")) {
    sendError("project '_user_*' does not support daemons (no home pod, "
            + "daemon would lose its anchor on every Eddie reconnect)");
    closeWs();
    return;
}
```

Eddie-/Marvin-Bezug: das ist kein Loch. Wenn Eddie (in seinem
User-Projekt) auf einen Daemon zugreifen will, instruiert er einen
Arthur in dem Projekt das den Daemon hat — Task-Delegation,
existierende Patterns. Eddie selbst muss den Daemon nicht direkt
sehen.

### 5.3 Name-Kollision

Zwei Foots versuchen sich als `(acme, ops, server-prod-01)` zu
registrieren:

- Erster gewinnt, bleibt in der Registry.
- Zweiter bekommt einen Log-Warning (`"daemon name collision: …"`),
  sein Manifest wird verworfen, **aber seine WS bleibt offen** (sonst
  kicken wir versehentlich einen legitimen Reconnect raus, wenn die
  Server-Uhr lokal anders ist).
- Begründung: silent-replace ist ein leiser DoS-Vektor (jeder mit
  WS-Zugriff könnte einen laufenden Daemon „kapern"). First-wins ist
  sicherer und gibt dem User klares Feedback im Brain-Log.
- **Reconnect-Edge-Case**: derselbe Foot connectet nochmal (alte WS
  noch nicht abgebaut). Heuristik: wenn `Disconnect`-Event der alten
  WS innerhalb ~5s nach `Register`-Event der neuen kommt, ist das
  vermutlich ein flackernder Reconnect — Log auf INFO, nicht WARN.

### 5.4 Disconnect

WS-Close-Hook ruft `daemonRegistry.unregister(wsSession)` auf, der
Eintrag verschwindet. Der nächste Invoke gegen das `foot_daemon`-Tool
liefert eine ToolException „daemon offline since `<lastSeenAt>`".

`staleAfterSeconds > 0` (Phase C): statt sofort zu droppen, hält der
Brain die letzte Manifest-Snapshot noch `N` Sekunden vor — die
Sub-Tools bleiben im Tool-Listing sichtbar (mit Marker), aber Invokes
schlagen sofort fehl. Nützlich für „mein Server bootet kurz neu".

### 5.5 Reconnect

Foot-Daemon-Hauptschleife: WS-Disconnect → backoff (1s, 2s, 5s, 10s,
30s, dann konstant 30s) → reconnect-Versuch mit gleichen Flags. Bei
Erfolg: neuer Eintrag in Registry, gleicher Name, Tools sind wieder
da. Brain invalidiert nach `register()` automatisch den
ServerTool-Cache des Projekts → Sub-Tools fresh.

### 5.6 Manifest-Refresh

Foot kann jederzeit ein neues `CLIENT_TOOL_REGISTER` schicken
(existierender Push-Mechanismus). Brain ersetzt `DaemonRef.manifest`,
invalidiert den ServerTool-Cache. Nützlich für Hot-Plug von
Foot-Plugins.

## 6. Cross-Session-Invoke

```
chat-session-X: tool-call server_prod_01__client_exec_run({command: "uptime"})
brain (FootDaemonToolSource):
    1. parse sub-tool: subToolName=client_exec_run, params={command: "uptime"}
    2. daemonRegistry.find(DaemonKey(acme, ops, server-prod-01))
       → DaemonRef (or empty → throw ToolException "daemon offline")
    3. if exposedTools-whitelist is set AND subToolName not in it → ToolException
    4. correlationId = UUID
    5. clientToolChannel.sendInvoke(daemonRef.wsSession, correlationId,
                                    subToolName, params)
    6. await CLIENT_TOOL_RESULT with same correlationId (existing
       Map<correlationId, CompletableFuture> in ClientToolResultHandler)
       → bounded timeout (configurable via parameters.timeoutSeconds, default 60s)
    7. return result blob to chat-session-X
```

Schritt 6 existiert schon für same-session client-tools — keine neue
Concurrency-Logik. Der einzige Unterschied: die Ziel-WS ist nicht
`chat-session-X.wsSession`, sondern `daemonRef.wsSession`.

### 6.1 Wo läuft das Tool-Result hin?

Result-Routing ist heute schon per `correlationId` an die
Future-Map gebunden — die Caller-Session wartet auf die Future, nicht
auf eine session-spezifische Inbox. Cross-Session ist also schon
transparent gelöst.

## 7. Security

- **Auth** für den Daemon: existierender WS-Auth-Pfad (JWT mit
  Tenant+User-Identität). Service-Accounts für headless-Setups sind
  eine User-Variante — `User.flags: {serviceAccount: true}`, kein
  Login-Pfad, langer Token-TTL. Wenn das noch nicht existiert: kleine
  Erweiterung im User-Service, kein Architektur-Add-on.
- **Sichtbarkeit**: ServerTool ist project-scoped wie alle anderen
  Tools. Nur Project-Admins können `foot_daemon`-Configs anlegen.
  → Damit kann nicht jeder User einen Daemon „einschmuggeln" und sich
  damit cross-projekt FS-Zugriff verschaffen.
- **Whitelist** (`parameters.exposedTools`): Tenant-Admin kann
  bewusst nur `client_fs_read` exposen, nicht `client_exec_run` —
  read-only Daemon-Variante.
- **Daemon-Connect-Auth** vs. **Tool-Invoke-Auth**: der Daemon-User
  muss `daemon-host`-Rechte im Projekt haben (neuer fine-grained
  Permission-Typ — oder vereinfacht: Project-Admin reicht). Der
  Caller (Chat-User) muss Tool-Invoke-Recht haben (existierend).
  Beide Auth-Pfade sind unabhängig.

## 8. Phasen-Plan

### Phase A — Daemon-Profil + Registry (~3h)

A1. `vance-foot` CLI: `--profile daemon --project <p> --name <x>` Flags;
    headless-Bootstrap (TUI aus, kein Stdin-Read, Log nach Datei).
A2. WS-Welcome-Message um `profile` + `daemonName` erweitern
    (`WelcomeData`-DTO + foot-side handshake).
A3. Brain: `DaemonConnectHandler`, validiert + reject `_user_*` projects,
    routet WS auf Home-Pod (existierende Logik), legt Registry-Eintrag.
A4. Brain: `DaemonRegistry` Service (ConcurrentHashMap, find/register/
    unregister/touch).
A5. Brain: Disconnect-Hook in `VanceWebSocketHandler` ruft
    `unregister(session)` für Daemon-Sessions auf.
A6. Tests: Registry unit (collision-first-wins, unregister, listInProject);
    Connect-Reject für `_user_*`.

**Acceptance:** `vance-foot --profile daemon --project ops --name x`
connectet erfolgreich, taucht in einem (neuen) Insights-Endpoint
`/admin/daemons` auf, verschwindet bei Disconnect.

### Phase B — `foot_daemon` ServerTool + Invoke-Routing (~3h)

B1. Neuer `ToolType` `foot_daemon` + DTOs (Parameters: `daemonName`,
    `exposedTools?`, `timeoutSeconds?`, `staleAfterSeconds?`).
B2. `FootDaemonToolSource implements ToolSource` — bei Discovery:
    Registry-Lookup, Sub-Tool-Set bilden aus Daemon-Manifest, optional
    durch `exposedTools` filtern. Cached pro Tool-Discovery-Lauf.
B3. Sub-Tool-Invoke: `FootDaemonToolSource.invoke(subToolName, params)` →
    `clientToolChannel.sendInvoke(daemonRef.wsSession, …)` → CompletableFuture-await.
B4. Cache-Invalidierung: bei `register/unregister/touch` mit Manifest-Diff
    → `ServerToolCacheInvalidator.invalidate(tenantId, projectId)`.
B5. Tests: invoke-routes-to-daemon (mit ClientToolChannel-Mock),
    invoke-throws-when-offline, exposedTools-whitelist greift,
    timeout-greift.

**Acceptance:** `server_prod_01__client_exec_run({command: "uptime"})`
aus einem Chat liefert echtes `uptime`-Output vom Daemon-Host;
Disconnect des Daemons → nächster Invoke wirft saubere Exception.

### Phase C — Stale-Markierung + Reconnect-UX (~1h)

C1. `staleAfterSeconds` > 0: Disconnect → Eintrag bleibt mit
    `stale=true` Flag, Sub-Tools weiter im Listing sichtbar (mit
    `[stale]`-Suffix in Description), Invokes schlagen mit klarer
    Message fehl.
C2. Cleanup-Scheduler droppt stale-Einträge nach `staleAfterSeconds`.
C3. Reconnect: register-call findet stale-Eintrag, ersetzt ihn,
    Cache-Invalidate.
C4. Insights-Endpoint zeigt `online | stale (seit Xs) | offline`.

**Acceptance:** Daemon kurz killen, Reconnect → kein Tool-Listing-Flicker
beim Chat-User.

### Phase D — Admin-UX

Drei mögliche Schienen, umgesetzt:

1. **`server-tools/<name>.yaml` direkt schreiben** — schon ab Phase B
   da (`FootDaemonToolFactory` ist ein normaler `ToolFactory`).
2. **Tool-Template `foot-daemon`** in `vance-kits/tools/foot-daemon/` —
   Inputs `daemonName` + `description` + `timeoutSeconds`, generiert die
   ServerTool-Yaml. Über Web-UI Wizard / anus / chat-agent aufrufbar.
   Surface-Pfad: `documents/server-tools/foot-daemon.yaml`. PostInstall:
   `kind: notice` mit Anleitung zum daemon-Prozess.
3. **Chat-Agent-Tool `daemon_register`** mit Conversational-Wizard —
   nicht gebaut. Das v2-Template plus der ergänzte Eddie-Manual reichen
   für den Conversational-Pfad; ein dedizierter Wizard-Tool wäre nur
   für absolute Newbies hilfreich.

**Acceptance Phase D:**
- Project-Admin kann via `doc_write` eine `server-tools/foot-daemon.yaml`
  ablegen und die Sub-Tools tauchen sofort im Project-Tool-Listing auf.
- Tool-Templates-Wizard zeigt `foot-daemon` im Catalog (sobald
  `anus tool-templates update --tenant <t>` gelaufen ist).
- `kind: notice` PostInstall trägt die "starte den daemon mit X"-
  Anweisung zurück an den User; Web-UI rendert sie im Result-Modal
  (keine extra Action-Button-Logik nötig).

## 9. Tests / Acceptance

| Test | Phase | Was wird abgefangen |
|---|---|---|
| `DaemonRegistryTest` | A | first-wins collision, unregister-by-session, listInProject filter |
| `DaemonConnectHandlerTest` | A | rejects `_user_*`, routes to home-pod, populates registry |
| `FootDaemonToolSourceTest` | B | sub-tool expansion, offline → ToolException, whitelist filter, timeout |
| `FootDaemonInvokeIntegrationTest` (opt-in, qa/) | B | Real foot daemon + real chat session, cross-session invoke roundtrip |
| `StaleHandlingTest` | C | stale-flag, drop-after-timeout, replace-on-reconnect |

## 10. Bewusst NICHT in v1

- **Cluster-wide Daemon-Sichtbarkeit.** Cross-Tenant oder Cross-Pod-Daemon
  pools sind nicht da; jeder Daemon ist project-scoped. Wenn jemand
  später einen tenant-weiten „shared infrastructure daemon" braucht,
  separate Diskussion.
- **Daemon-zu-Daemon-Aufrufe.** Ein Daemon, der einen anderen Daemon
  aufruft, geht nicht. Brauchen wir vermutlich nie — Daemon ist eine
  Tool-Quelle, kein Tool-Konsument.
- **Persistierte Tool-Manifeste.** Wenn ein Daemon zwei Tage offline
  ist, sind seine Tools nicht via Mongo cachebar. Wer Tools auch
  offline sehen will, soll die `foot_daemon`-ServerTool-Config selbst
  pflegen — der Daemon ist die Source-of-Truth seines Manifests.
- **Streaming-API für Sub-Tool-Calls.** Exec ist poll-based; alle
  anderen Client-Tools sind one-shot. Streaming wäre ein WS-Protokoll-
  Add-on; YAGNI.
- **Migrations-/Failover-Logik für Home-Pod-Wechsel.** Wenn ein Projekt
  seinen Home-Pod wechselt, sind alle Daemons disconnected — sie
  reconnecten gegen den neuen Pod (Foot-Reconnect-Loop handhabt das).

## 11. Vor-Implementation-Entscheidungen

Alle drei vor Phase A offenen Punkte sind geklärt:

- **Service-Account-User**: existiert. Konvention: Username beginnt
  mit `_` (z.B. `_daemon-prod-01`). Phase A nutzt den existierenden
  Mechanismus — kein User-Service-Patch nötig. Der Daemon-Auth-Token
  ist ein ganz normaler User-Token, nur dass der User per
  Namens-Konvention als Service-Account erkannt wird.
- **Admin-Endpoint**: eigener `DaemonAdminController` neben den
  anderen Admin-Controllern (`/brain/{tenant}/admin/daemons`). Gleiche
  Auth-Posture (Tenant-Admin). Eigene Datei, keine Co-Location mit
  fremdem Code.
- **Foot-Headless-Logging**: file-based Default für `profile=daemon`,
  Datei unter `~/.vance/foot-daemon-<projectId>-<daemonName>.log`
  (rotiert nach üblichem logback-Pattern). Terminal-Output bleibt für
  `profile=default` unverändert.
