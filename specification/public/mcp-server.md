# Vancetope — MCP Server

> Vancetope exponiert sein **eigenes** Tool-Inventar als **MCP-Server** unter
> `POST /brain/{tenant}/mcp`. Ein externer MCP-Client (Claude Code, Cursor,
> beliebiger MCP-Host) verbindet sich, ruft `tools/list` und `tools/call` und
> arbeitet damit im Projekt genauso, wie es der interne LLM tut — dieselben
> Tools, dieselbe Permission-Kette. Transport ist JSON-RPC 2.0 über Streamable
> HTTP; Auth ist der bestehende Bearer-JWT.
>
> **Abgrenzung:** Dies ist die **Server**-Richtung. Vancetope als MCP-**Client**
> (Vancetope ruft fremde MCP-Server auf) ist [`mcp-tool-routing.md`](mcp-tool-routing.md)
> + [`server-tools.md`](server-tools.md). Beide teilen sich den JSON-RPC-Envelope-
> Code (`McpJsonRpc`).
>
> **Status:** v1 implementiert. Ausgelegt für **geschlossene Testsysteme / interne
> Netze** — nicht für Internet-Exposition gehärtet (kein API-Key-System, kein
> Tool-Result-Cap; siehe §8). Login per OAuth (Discovery aus dem 401,
> Browser-Login + Consent) liefert der OAuth-Server.
>
> Siehe auch: [`live-ws.md`](live-ws.md) · [`permission-system.md`](permission-system.md) · `identity-credentials.md`

> **Zweite Tür:** Diese Spec beschreibt die **globale** Fläche `POST /brain/{tenant}/mcp`
> (volles Tool-Inventar, Grenze = Grants des Accounts). Das reglementierte, projektscharfe
> Gegenstück für externe Agenten — `POST /brain/{tenant}/mcp/{project}`, feste `doc_*`-Allow-List,
> `_vance/config/mcp-access.yaml`, Integration-Token-Profil `mcp-project` — ist eine eigene Spec:
> [`mcp-project-access.md`](mcp-project-access.md).

---

## 1. Zweck

Ein externer Agent soll Dinge in Vancetope **anlegen und verändern** können —
Dokumente, Apps (Workbook, Canvasbook), Kits, Ausführungen — ohne dass man die
71 SPA-orientierten REST-Controller einzeln als Agenten-API dokumentiert.

Die Einsicht: Vancetope hat sein Agenten-API bereits gebaut. Es heißt **Tools**, nicht
REST. Das interne Tool-Interface
(`Tool`)
trägt exakt das MCP-Schema — `name`, `description`, JSON-Schema-`paramsSchema`,
`invoke`. Ein MCP-Server-Adapter muss daher im Kern nur zwei Dinge mappen:

- `tools/list` → das Tool-Katalog-Listing des Projekts
- `tools/call` → eine Tool-Invocation

Der externe Agent bekommt damit dieselbe Handlungsfläche wie der interne LLM.
Das ist bewusst deckungsgleich mit der Vancetope-Grundidee: **alles ein Dokument,
agenten-steuerbar** — die externe Exposition ist keine neue API, sondern eine
zweite Tür in dieselbe Tool-Ebene.

## 2. Endpoint & Transport

Ein einziger Endpoint, implementiert in
`McpServerController`:

| Route | Methode | Zweck |
|-------|---------|-------|
| `/brain/{tenant}/mcp` | `POST` | JSON-RPC-2.0-Frames (siehe §3) |
| `/brain/{tenant}/mcp` | `GET` | `405 Method Not Allowed` — es wird **kein** server-initiierter SSE-Stream angeboten (spec-konform) |

**Transport = MCP „Streamable HTTP".** Jeder POST trägt genau ein JSON-RPC-Frame
im Body und bekommt genau eine JSON-Antwort (`Content-Type: application/json`).
Es gibt bewusst **keine** SSE-Upgrade-Antwort und **keine** `Mcp-Session-Id`: der
Server ist stateless, jeder POST ist über den Bearer selbst-authentifizierend.
Server→Client-Notifications (z.B. `tools/list_changed`) sind nicht Teil von v1 —
genau deshalb reicht die synchrone JSON-Antwort.

Der Query-Parameter `projectId` (Business-Name des Projekts, nicht die Mongo-Id)
scopet den Tool-Katalog. Fehlt er, fällt der Server auf das tenant-weite
System-Projekt (`_tenant`,
`HomeBootstrapService.TENANT_PROJECT_NAME`)
zurück. MCP-Clients konfigurieren eine feste Server-URL — der Query-Param an der
URL ist der natürliche, statische Ort für die Projekt-Wahl:

```
POST /brain/acme/mcp?projectId=showcase
```

## 3. JSON-RPC-Methoden

Die Protokoll-Logik liegt HTTP-frei in
`McpServerService`.
Vier Methoden sind implementiert — die, die ein MCP-Client für reine Tool-Nutzung
braucht:

| Methode | Params | Result |
|---------|--------|--------|
| `initialize` | `{protocolVersion?, capabilities?, clientInfo?}` | `{protocolVersion, capabilities:{tools:{listChanged:false}}, serverInfo:{name:"vance-brain", version}}` |
| `notifications/initialized` | — (Notification, keine `id`) | HTTP `202`, kein Body |
| `ping` | — | `{}` |
| `tools/list` | `{}` | `{tools:[{name, description, inputSchema}, …]}` |
| `tools/call` | `{name, arguments}` | `{content:[{type:"text", text}], isError}` |

Die MCP-Revision ist `2025-03-26` (spiegelt die Client-Seite in
`McpConnection`). `initialize` **echot** die vom Client angeforderte
`protocolVersion` zurück, wenn vorhanden — der Envelope ist versions-agnostisch.

### 3.1 `tools/list`

Der Katalog kommt aus
`ServerToolService.listAll(tenant, project, ctx)`
— das ist die server-verwaltete Sicht (Built-in-Beans + konfigurierte Cascade
`project → _tenant → built-in`). Bewusst **nicht**
`ToolDispatcher.resolveAll`: Client-gepushte Foot-Tools (`ClientToolSource`) und
Skill-Script-Tools werden **nicht** nach außen exponiert, weil sie eine
Live-WS-Verbindung mit Profil voraussetzen.

Pro Tool wird gemappt: `name` ← `name()`, `description` ← `description()`,
`inputSchema` ← `paramsSchema()`. `paramsSchema()` ist bereits ein
JSON-Schema-`object` und wird 1:1 durchgereicht; ein leeres oder typloses Schema
bekommt die minimale Hülle `{type:"object", properties:{}}`, damit strikte
Clients es akzeptieren.

### 3.2 `tools/call`

Invocation läuft über
`ToolDispatcher.invoke(name, arguments, ctx)`
— **nicht** direkt `tool.invoke`. Der Dispatcher ist die Trust-Grenze: er
erzwingt `permissionService.enforce(…, Action.EXECUTE)` (§7), löst Team-Grants
auf, macht Health-/Cooldown-Tracking und reichert Fehlermeldungen mit
`troubleshootingHint` an.

Der `ToolInvocationContext`
wird pro Call gebaut: `tenantId` aus dem Pfad/JWT, `projectId` aus dem
Query-Param, `userId` aus dem authentifizierten Account; `sessionId`/`processId`
sind `null` (Invocation außerhalb eines Think-Prozesses).

Das flache Result-`Map` des Tools wird als JSON serialisiert und in **einen**
Text-Content-Block verpackt: `{content:[{type:"text", text:<json>}], isError:false}`.

## 4. Fehlermodell

Zwei Fehlerkanäle, sauber getrennt:

- **Protokoll-Fehler** → JSON-RPC-`error`-Frame mit Code:
  - `-32700` Parse-Fehler (Body kein gültiges JSON; `id: null`)
  - `-32601` Methode unbekannt
  - `-32602` `tools/call` ohne `name`
- **Tool-Ausführungsfehler** (`ToolException` aus erfolgreichem Dispatch) →
  **kein** JSON-RPC-Error, sondern eine **erfolgreiche** Response mit
  `{content:[{type:"text", text:<message>}], isError:true}`. Das ist
  MCP-Konvention: der aufrufende Client-LLM sieht den Fehlertext und kann
  reagieren, statt einen Protokoll-Abbruch zu bekommen. Beispiel: ein
  `document_locked`-Fehler wird als `isError:true`-Content mit der
  Lock-Erklärung durchgereicht.

## 5. Authentifizierung

Auth ist die **bestehende** Bearer-JWT-Kette — **keine** neue Infrastruktur. Der
Pfad `/brain/{tenant}/mcp` fällt automatisch korrekt durch
`BrainAccessFilter`:
JWT-Pflicht greift, `TokenType.ACCESS` wird akzeptiert, und der Filter erzwingt
`pathTenant == claims.tenantId()` (Tenant-Isolation geschenkt). Der Token kommt
über `Authorization: Bearer <jwt>`.

Für einen **nicht-interaktiven Agenten** (kein Mensch, der sich einloggt) ist der
saubere Weg ein **Service-Account**
(Username mit `_`-Prefix, siehe `identity-credentials.md`)
mit `loginEnabled=true` + Passwort:

```bash
# 24h-Access-Token holen:
curl -X POST https://<brain>/brain/<tenant>/access/_showcase \
     -H 'Content-Type: application/json' -d '{"password":"…"}'
# → { "token": "<jwt>", "expiresAtTimestamp": …, "refreshToken": … }
```

Der Token lebt 24h. Der Client trägt ihn statisch als Bearer-Header. Ein
`REFRESH`-Token wird vom Filter als Bearer **abgelehnt** — der Client kann sich
nicht selbst refreshen; nach Ablauf wird neu geminted. (Ein langlebiges
API-Key-System ist v2, §8.)

**Zwei weitere Wege, beide verengt auf genau diese Tür** (Profil `mcp`):

- **OAuth** (oauth-server.md): der Client trägt nur die URL
  ein; der `401` nennt im `WWW-Authenticate` die Protected-Resource-Metadaten,
  der Client meldet sich im Browser an, der Mensch stimmt zu. Access 1 h,
  rotierender Refresh-Token.
- **Integration-Token** mit Profil `mcp` ([integration-tokens.md](integration-tokens.md)),
  langlebig und widerrufbar.

Beide brauchen zusätzlich einen Eintrag in `_vance/config/mcp-global-access.yaml`
des `_tenant`-Projekts — der Tenant-Admin entscheidet, wer den vollen
Tool-Katalog an ein fremdes Programm geben darf (oauth-server.md §6.2).
Fail-closed: ohne Datei kommt kein verengter Ausweis durch diese Tür. Der volle
Login-Token oben ist davon nicht betroffen.

## 6. Client-Konfiguration

Beispiel für einen MCP-Host (Claude Code / Cursor), Streamable-HTTP-Server mit
statischem Bearer:

```json
{
  "mcpServers": {
    "vance": {
      "type": "http",
      "url": "https://<brain>/brain/<tenant>/mcp?projectId=<projekt>",
      "headers": { "Authorization": "Bearer <jwt>" }
    }
  }
}
```

Nach `initialize` liefert `tools/list` das komplette Tool-Inventar des Projekts;
der Agent ruft `document_create`, `workbook_app_create`, `canvasbook_page_create`
etc. direkt auf.

## 7. Autorisierung — wo die Grenze wirklich liegt

Es gibt in v1 **keinen** Tool-Allow-List-Filter im MCP-Server. Auf einem
geschlossenen Testsystem wird das komplette Inventar exponiert. Das ist eine
bewusste Entscheidung, kein Versäumnis:

**Ein Filter, der als Setting oder Tenant-Dokument liegt, wäre self-defeating** —
sobald der Agent ein Tool hat, das Settings/Permissions/`_vance/`-Dokumente
schreibt (`setting_*`, `doc_write`), kann er die Sperre
selbst aufheben. Die Sperre läge im Zugriffsbereich dessen, den sie sperren soll.

Die **wirksame** Grenze liegt an zwei Orten außerhalb der Tool-Reichweite des
Accounts:

1. **Die Rollen des aufrufenden Accounts.**
   `ToolDispatcher.invoke` erzwingt pro Aufruf `Action.EXECUTE` gegen die
   Identität aus dem `ToolInvocationContext` (siehe
   [`permission-system.md`](permission-system.md)). Ist `_showcase` nur
   READER/MEMBER eines Projekts (kein ADMIN), scheitern Schreibzugriffe auf
   `_vance/…` (Projekt-ADMIN nötig) automatisch, und Rollen ändert kein Tool —
   die `role_request_*`-Tools fragen nur an. Das ist der eigentliche Filter, und
   er ist manipulationssicher, weil die Rollen nicht über Tools des Accounts
   änderbar sind.
2. **Eine optionale Server-Config-Allowlist** (`application.yaml`, **nie** ein
   Tenant-Dokument), ausgewertet in `McpServerService`. Andockpunkt ist im
   Service-Javadoc markiert (`toolsList`/`toolsCall`). v2 (§8).

Für den Testbetrieb: `_showcase` bekommt die Rechte, die der Showcase braucht;
später einfach die Grants beschneiden — kein Code-Change nötig, die
Enforcement-Kette greift schon.

## 7a. Betreiber-Schalter pro Tür

Die drei externen Türen — globaler MCP (`/mcp`), Agents (`/agents`) und Projekt-MCP
(`/mcp/{project}`) — lassen sich pro Mandant vom Betreiber sperren. Schalter sind
Settings im `_tenant`-Projekt, im geschützten `vancetope.*`-Namensraum, also nur über die
Admin-Shell (anus, `force`-Familie) setzbar:

| Setting | Tür |
|---|---|
| `vancetope.mcp.brain.enabled` | `/mcp` |
| `vancetope.mcp.agents.enabled` | `/agents` |
| `vancetope.mcp.project.enabled` | `/mcp/{project}` |

Offen ist der Default; nur der Wert `false` schließt die Tür. Eine geschlossene Tür antwortet
`403`, bevor Tokens oder Zugriffskonfiguration ausgewertet werden. Der OAuth-Consent verweigert
Grants für eine geschlossene Tür. Die Werte werden mit kurzer TTL (15 s) gelesen — der
Schalter ist ein Not-Aus, kein Cache-Thema. Er sperrt nur den externen Zugang; interne
Aufrufer (Web-UI, foot, Trillian) laufen nicht über diese Türen. Die feinere Schicht
(`mcp-access.yaml`, `mcp-global-access.yaml`, Exposure) bleibt davon getrennt.

## 8. Grenzen (v1) & Reserviert (v2)

- **Nur `initialize`/`tools/list`/`tools/call`/`ping`.** Keine MCP-`resources`-,
  `prompts`- oder `sampling`-Capabilities. Ein externer Agent nutzt Vancetope-Tools,
  nicht Vancetope-Ressourcen-Handles.
- **Kein Server-Push.** Keine SSE, kein `notifications/tools/list_changed`. Ein
  Client, der Tool-Änderungen sehen will, ruft `tools/list` erneut.
- **Kein API-Key-System.** Nur 24h-`ACCESS`-Token (Service-Account-Login) oder
  out-of-band geminteter Token. Langlebige API-Keys für Service-Accounts sind v2.
- **Kein Tool-Result-Cap.** Der interne Pfad kürzt große Tool-Results
  (`ToolResultStorage`); der MCP-Pfad reicht sie ungekürzt an den Client. Bei
  Exposition außerhalb eines Testsystems ist ein Cap angeraten.
- **Kein JSON-RPC-Batching.** Der Body muss ein einzelnes JSON-Objekt sein
  (`McpJsonRpc.parse` akzeptiert kein Top-Level-Array).
